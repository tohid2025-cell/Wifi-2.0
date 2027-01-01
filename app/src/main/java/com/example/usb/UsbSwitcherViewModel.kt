package com.example.usb

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.hardware.usb.UsbRequest
import android.net.Uri
import android.net.VpnService
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import android.content.pm.PackageInstaller
import com.example.BuildConfig
import com.example.update.ApkInstallDiagnostics
import com.example.update.ApkInstallEventBus
import com.example.update.ApkInstallVerifier
import com.example.update.ApkUpdateInstaller
import com.example.update.GitHubRepoConfig
import com.example.update.GitHubUpdateOutcome
import com.example.update.PackageInstallerCallbackEvent
import com.example.update.UpdateCooldownState
import com.example.update.UpdateCooldownStateMachine
import com.example.update.UpdateErrorKind
import com.example.update.UpdateUiState
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class UsbSwitcherViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val ACTION_USB_PERMISSION = "com.example.usb.ACTION_USB_PERMISSION"
        private const val MAX_LOG_ENTRIES = 2500
        private const val MAX_FULL_LOG_ENTRIES = 12000
    }

    private enum class FirmwareRunMode {
        FULL_UPLOAD,
        DIAG_0X8000,
        SPLIT_0X8000,
    }

    private val appContext: Context = application.applicationContext
    private val usbManager: UsbManager? =
        appContext.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val logIdGen = AtomicLong(0L)
    private val timeFormatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val logLock = Any()
    private val fullLogs = mutableListOf<LogEntry>()
    private val compactLogProcessor = CompactLogProcessor()
    private val latestStepSummaries = mutableMapOf<Int, String>()
    private val stepSummaryTitleRegex = Regex("^=== STEP (\\d+[a-z0-9+]*) SUMMARY:")

    private class SupervisorSessionProfile(
        val ssid: String,
        private val passphraseChars: CharArray,
        @Volatile var wantVpn: Boolean,
    ) {
        fun copyPassphrase(): CharArray = passphraseChars.copyOf()
        fun passphraseLength(): Int = passphraseChars.size
        fun zero() {
            passphraseChars.fill('\u0000')
        }
    }

    private var pendingActionAfterPermission: (() -> Unit)? = null
    @Volatile
    private var pendingPermissionDeferred: CompletableDeferred<Boolean>? = null
    private var reenumerationTimeoutJob: Job? = null
    private var quickConnectJob: Job? = null
    private var supervisorJob: Job? = null
    private var usbReplugWatcherJob: Job? = null
    private val usbAttachSignalChannel = Channel<Unit>(Channel.CONFLATED)
    private val onlineLookupInFlight = mutableSetOf<String>()
    @Volatile
    private var activeSupervisorProfile: SupervisorSessionProfile? = null
    @Volatile
    private var awaitingUsbReplugResume: Boolean = false
    @Volatile
    private var manualDisconnectRequested: Boolean = false
    @Volatile
    private var supervisorInReconnectOrTransition: Boolean = false
    @Volatile
    private var lastRecordedDropReason: String? = null
    @Volatile
    private var quickConnectOwnsFlow: Boolean = false
    @Volatile
    private var step1AwaitingSummary: Boolean = false
    @Volatile
    private var activeInstallSessionId: Int = -1
    @Volatile
    private var currentActiveStage: String = "App startup"
    private var updateCooldownJob: Job? = null
    private var anrWatchdog: AnrWatchdog? = null

    private val _uiState = MutableStateFlow(
        UsbSwitcherUiState(
            isUsbHostSupported = appContext.packageManager.hasSystemFeature(
                PackageManager.FEATURE_USB_HOST,
            ),
            openAuthAssocTargetSsid = Mt7601uMgmtFrames.TARGET_SSID,
            wpa2Passphrase = "",
            savePassphraseEncrypted = true,
            hasSavedEncryptedPassphrase = false,
            savedSsids = emptySet(),
            quickConnectStatus = QuickConnectStatus.Idle,
            keepRunningInBackground = BackgroundPersistencePrefs.isKeepRunningInBackground(appContext),
            floatingSignalBubbleEnabled = BackgroundPersistencePrefs.isFloatingBubbleEnabled(appContext),
            floatingBubbleSizeDp = BackgroundPersistencePrefs.getFloatingBubbleSizeDp(appContext),
            floatingBubbleStyle = BackgroundPersistencePrefs.getFloatingBubbleStyle(appContext),
            floatingBubbleVisibilityMode = BackgroundPersistencePrefs.getFloatingBubbleVisibilityMode(appContext),
            floatingBubbleShowSpeed = BackgroundPersistencePrefs.isFloatingBubbleShowSpeed(appContext),
            floatingBubbleSpeedMode = BackgroundPersistencePrefs.getFloatingBubbleSpeedMode(appContext),
            floatingBubbleSpeedTextSize = BackgroundPersistencePrefs.getFloatingBubbleSpeedTextSize(appContext),
            dongleMacState = DongleMacManager.let {
                it.loadPrefs(appContext)
                it.state.value
            },
            wpsEnabled = WpsPreferences.isWpsEnabled(appContext),
            vpnAppRouting = VpnAppRoutingStore.loadUiState(appContext, Mt7601uVpnController.isActive()),
            customHexInput = ScsiBotProtocol.DEFAULT_PRESETS.first().hexPayload,
            secondaryHexInput = ScsiBotProtocol.DEFAULT_PRESETS.first().secondaryHexPayload,
            firmwareState = FirmwareUiState(
                downloadUrl = Mt7601uFirmwareStorage.getSavedUrl(appContext),
            ),
            updateState = run {
                val cached = GitHubRepoConfig.loadCachedSnapshot(appContext)?.toSuccessOutcome(
                    installedVersionCode = BuildConfig.VERSION_CODE,
                    installedVersionName = BuildConfig.VERSION_NAME,
                    fromCache = true,
                )
                val rlUntil = GitHubRepoConfig.getRateLimitResetUntilMs(appContext)
                val now = System.currentTimeMillis()
                val rlActive = rlUntil > now
                val rlMins = if (rlActive) GitHubRepoConfig.formatRateLimitRemainingMinutes(rlUntil, now) else 0L
                UpdateUiState(
                    autoCheckEnabled = GitHubRepoConfig.isAutoCheckEnabled(appContext),
                    updatedToVersionLabel = GitHubRepoConfig.detectUpdatedVersionBanner(appContext),
                    updateAvailable = cached?.updateAvailable ?: false,
                    sourceRepo = cached?.repoFullName,
                    remoteIdentifier = cached?.remoteIdentifier,
                    releaseTag = cached?.releaseTag,
                    cleanVersionLabel = cached?.cleanVersionLabel,
                    parsedVersionCode = cached?.parsedVersionCode,
                    commitShaShort = cached?.releaseTag,
                    commitMessage = cached?.releaseNotes,
                    publishedAt = cached?.publishedAt,
                    downloadUrl = cached?.downloadUrl ?: GitHubRepoConfig.RELEASES_URL,
                    hasDirectApkAsset = cached?.hasDirectApkAsset ?: false,
                    apkSizeBytes = cached?.apkSizeBytes ?: 0L,
                    expectedApkSha256 = cached?.expectedApkSha256,
                    assetReady = cached?.assetReady ?: true,
                    updateSourceLabel = cached?.sourceLabel,
                    lastCheckedAtMs = cached?.checkedAtMs ?: 0L,
                    isRateLimited = rlActive,
                    rateLimitResetUntilMs = if (rlActive) rlUntil else 0L,
                    rateLimitRemainingMin = rlMins,
                    statusMessage = if (rlActive) GitHubRepoConfig.formatRateLimitMessage(rlUntil, now) else null,
                )
            },
            lastExitNotice = AppExitTracker.lastExitNotice,
            showRestartScanHint = AppExitTracker.didRestartAfterAbnormalExit,
        ),
    )
    val uiState: StateFlow<UsbSwitcherUiState> = _uiState.asStateFlow()

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            val device = IntentCompat.getParcelableExtra(
                intent,
                UsbManager.EXTRA_DEVICE,
                UsbDevice::class.java,
            )

            when (action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val devLabel = device?.let { formatVidPid(it.vendorId, it.productId) } ?: "unknown"
                    val deferred = pendingPermissionDeferred
                    if (deferred != null) {
                        pendingPermissionDeferred = null
                        if (granted) {
                            appendLog(
                                LogLevel.SUCCESS,
                                "USB permission GRANTED for $devLabel",
                                device?.deviceName,
                            )
                            refreshDevices(silent = true)
                            deferred.complete(true)
                        } else {
                            appendLog(
                                LogLevel.ERROR,
                                "USB permission DENIED for $devLabel",
                                "User declined the Android USB permission dialog.",
                            )
                            _uiState.update {
                                it.copy(
                                    phase = SwitchPhase.Failed(
                                        message = "USB permission denied for $devLabel",
                                        detail = "Grant USB Host permission when prompted so the app can claim interface 0.",
                                    ),
                                )
                            }
                            deferred.complete(false)
                        }
                    } else if (granted) {
                        appendLog(
                            LogLevel.SUCCESS,
                            "USB permission GRANTED for $devLabel",
                            device?.deviceName,
                        )
                        refreshDevices(silent = true)
                        val pending = pendingActionAfterPermission
                        pendingActionAfterPermission = null
                        if (pending != null) {
                            pending.invoke()
                        } else {
                            _uiState.update { it.copy(phase = SwitchPhase.Idle) }
                        }
                    } else {
                        pendingActionAfterPermission = null
                        appendLog(
                            LogLevel.ERROR,
                            "USB permission DENIED for $devLabel",
                            "User declined the Android USB permission dialog.",
                        )
                        _uiState.update {
                            it.copy(
                                phase = SwitchPhase.Failed(
                                    message = "USB permission denied for $devLabel",
                                    detail = "Grant USB Host permission when prompted so the app can claim interface 0.",
                                ),
                            )
                        }
                    }
                }

                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    if (device != null) {
                        val summary = device.toSummary(usbManager?.hasPermission(device) == true)
                        val ifaceInfo = summary.interfaces.joinToString("\n") { intf ->
                            "if${intf.id}: class/sub/proto = ${intf.tripleHex()}, endpoints=${intf.endpoints.size}"
                        }
                        appendLog(
                            if (summary.isWifiTarget) LogLevel.SUCCESS else LogLevel.INFO,
                            "USB ATTACHED: ${summary.vidPidHex()} (${summary.productName ?: "USB Device"})",
                            "path=${summary.deviceName}\n$ifaceInfo",
                        )
                        _uiState.update {
                            it.copy(
                                lastAttachedVidPid = summary.vidPidHex(),
                                mt7601uProbeResult = if (summary.isWifiTarget) null else it.mt7601uProbeResult,
                                mt7601uEepromResult = if (summary.isWifiTarget) null else it.mt7601uEepromResult,
                                eepromStatusNote = if (summary.isWifiTarget) null else it.eepromStatusNote,
                                mt7601uMcuTestResult = if (summary.isWifiTarget) null else it.mt7601uMcuTestResult,
                                mcuStatusNote = if (summary.isWifiTarget) null else it.mcuStatusNote,
                                mt7601uMacInitResult = if (summary.isWifiTarget) null else it.mt7601uMacInitResult,
                                macInitStatusNote = if (summary.isWifiTarget) null else it.macInitStatusNote,
                                mt7601uBbpWcidResult = if (summary.isWifiTarget) null else it.mt7601uBbpWcidResult,
                                bbpWcidStatusNote = if (summary.isWifiTarget) null else it.bbpWcidStatusNote,
                                mt7601uBbpInitResult = if (summary.isWifiTarget) null else it.mt7601uBbpInitResult,
                                bbpInitStatusNote = if (summary.isWifiTarget) null else it.bbpInitStatusNote,
                                mt7601uRfInitResult = if (summary.isWifiTarget) null else it.mt7601uRfInitResult,
                                rfInitStatusNote = if (summary.isWifiTarget) null else it.rfInitStatusNote,
                                mt7601uCalResult = if (summary.isWifiTarget) null else it.mt7601uCalResult,
                                calStatusNote = if (summary.isWifiTarget) null else it.calStatusNote,
                                mt7601uRxdcCalResult = if (summary.isWifiTarget) null else it.mt7601uRxdcCalResult,
                                rxdcCalStatusNote = if (summary.isWifiTarget) null else it.rxdcCalStatusNote,
                                rxdcCalRestoreFailed = if (summary.isWifiTarget) false else it.rxdcCalRestoreFailed,
                                mt7601uPassiveScanResult = if (summary.isWifiTarget) null else it.mt7601uPassiveScanResult,
                                passiveScanStatusNote = if (summary.isWifiTarget) null else it.passiveScanStatusNote,
                                passiveScanRestoreFailed = if (summary.isWifiTarget) false else it.passiveScanRestoreFailed,
                                mt7601uActiveScanResult = if (summary.isWifiTarget) null else it.mt7601uActiveScanResult,
                                activeScanStatusNote = if (summary.isWifiTarget) null else it.activeScanStatusNote,
                                activeScanRestoreFailed = if (summary.isWifiTarget) false else it.activeScanRestoreFailed,
                                mt7601uOpenAuthAssocResult = if (summary.isWifiTarget) null else it.mt7601uOpenAuthAssocResult,
                                openAuthAssocStatusNote = if (summary.isWifiTarget) null else it.openAuthAssocStatusNote,
                                openAuthAssocRestoreFailed = if (summary.isWifiTarget) false else it.openAuthAssocRestoreFailed,
                                mt7601uWpa2HandshakeResult = if (summary.isWifiTarget) null else it.mt7601uWpa2HandshakeResult,
                                wpa2HandshakeStatusNote = if (summary.isWifiTarget) null else it.wpa2HandshakeStatusNote,
                                wpa2HandshakeRestoreFailed = if (summary.isWifiTarget) false else it.wpa2HandshakeRestoreFailed,
                                mt7601uWpa2CompleteResult = if (summary.isWifiTarget) null else it.mt7601uWpa2CompleteResult,
                                wpa2CompleteStatusNote = if (summary.isWifiTarget) null else it.wpa2CompleteStatusNote,
                                wpa2CompleteRestoreFailed = if (summary.isWifiTarget) false else it.wpa2CompleteRestoreFailed,
                                mt7601uDhcpResult = if (summary.isWifiTarget) null else it.mt7601uDhcpResult,
                                dhcpStatusNote = if (summary.isWifiTarget) null else it.dhcpStatusNote,
                                dhcpRestoreFailed = if (summary.isWifiTarget) false else it.dhcpRestoreFailed,
                                mt7601uDhcpPingResult = if (summary.isWifiTarget) null else it.mt7601uDhcpPingResult,
                                dhcpPingStatusNote = if (summary.isWifiTarget) null else it.dhcpPingStatusNote,
                                dhcpPingRestoreFailed = if (summary.isWifiTarget) false else it.dhcpPingRestoreFailed,
                                firmwareState = if (summary.isWifiTarget) {
                                    it.firmwareState.copy(firmwareRunning = null, lastComReg0Value = null)
                                } else {
                                    it.firmwareState
                                },
                            )
                        }
                        refreshDevices(silent = true)

                        if (summary.isWifiTarget) {
                            reenumerationTimeoutJob?.cancel()
                            appendLog(
                                LogLevel.SUCCESS,
                                "MT7601U 148F:7601 attached! Ready for Step 2 (registers) or Step 3 (firmware load).",
                            )
                            if (step1AwaitingSummary) {
                                step1AwaitingSummary = false
                                appendStepSummary(
                                    step = 1,
                                    passed = true,
                                    keyLine2 = "Device=${summary.vidPidHex()} (${summary.productName ?: "MT7601U"})",
                                    keyLine3 = "Mode switch + re-enumeration OK",
                                    statusLine4 = "path=${summary.deviceName} | perm=${summary.hasPermission}",
                                    errorCode = "NONE",
                                )
                            }
                            _uiState.update {
                                it.copy(phase = SwitchPhase.SwitchedToWifi(summary))
                            }
                            if (awaitingUsbReplugResume) {
                                usbAttachSignalChannel.trySend(Unit)
                            }
                        } else if (summary.isMassStorageTarget) {
                            if (_uiState.value.phase !is SwitchPhase.Switching &&
                                !awaitingUsbReplugResume &&
                                supervisorJob?.isActive != true
                            ) {
                                _uiState.update { it.copy(phase = SwitchPhase.Idle) }
                            }
                            if (awaitingUsbReplugResume) {
                                usbAttachSignalChannel.trySend(Unit)
                            }
                        }
                    } else {
                        appendLog(LogLevel.INFO, "USB ATTACHED broadcast received (no EXTRA_DEVICE)")
                        refreshDevices(silent = true)
                    }
                }

                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (device != null) {
                        val vidPid = formatVidPid(device.vendorId, device.productId)
                        appendLog(
                            LogLevel.WARN,
                            "USB DETACHED: $vidPid (${device.productName ?: "USB Device"})",
                            "path=${device.deviceName}",
                        )
                        val isWifiDetached = device.vendorId == UsbTargetConstants.TARGET_VID &&
                            device.productId == UsbTargetConstants.TARGET_WIFI_PID
                        val isMassDetached = device.vendorId == UsbTargetConstants.TARGET_VID &&
                            device.productId == UsbTargetConstants.TARGET_MASS_STORAGE_PID
                        if (isWifiDetached || isMassDetached) {
                            adapterInitializedThisSession = false
                            initializedUsbDeviceName = null
                        }
                        val handledBySupervisor = isWifiDetached &&
                            activeSupervisorProfile != null &&
                            !manualDisconnectRequested &&
                            !awaitingUsbReplugResume
                        if (isWifiDetached && Mt7601uSessionController.isActive()) {
                            Mt7601uSessionController.requestDisconnect(
                                context = appContext,
                                reason = "USB Detached",
                                detached = true,
                            )
                        }
                        if (handledBySupervisor) {
                            handleSupervisorUsbDetached("USB dongle unplugged ($vidPid)")
                        }
                        _uiState.update {
                            it.copy(
                                lastDetachedVidPid = vidPid,
                                adapterReadyThisSession = if (isWifiDetached || isMassDetached) false else it.adapterReadyThisSession,
                                mt7601uProbeResult = if (isWifiDetached) null else it.mt7601uProbeResult,
                                mt7601uEepromResult = if (isWifiDetached) null else it.mt7601uEepromResult,
                                eepromStatusNote = if (isWifiDetached) null else it.eepromStatusNote,
                                mt7601uMcuTestResult = if (isWifiDetached) null else it.mt7601uMcuTestResult,
                                mcuStatusNote = if (isWifiDetached) null else it.mcuStatusNote,
                                mt7601uMacInitResult = if (isWifiDetached) null else it.mt7601uMacInitResult,
                                macInitStatusNote = if (isWifiDetached) null else it.macInitStatusNote,
                                mt7601uBbpWcidResult = if (isWifiDetached) null else it.mt7601uBbpWcidResult,
                                bbpWcidStatusNote = if (isWifiDetached) null else it.bbpWcidStatusNote,
                                mt7601uBbpInitResult = if (isWifiDetached) null else it.mt7601uBbpInitResult,
                                bbpInitStatusNote = if (isWifiDetached) null else it.bbpInitStatusNote,
                                mt7601uRfInitResult = if (isWifiDetached) null else it.mt7601uRfInitResult,
                                rfInitStatusNote = if (isWifiDetached) null else it.rfInitStatusNote,
                                mt7601uCalResult = if (isWifiDetached) null else it.mt7601uCalResult,
                                calStatusNote = if (isWifiDetached) null else it.calStatusNote,
                                mt7601uRxdcCalResult = if (isWifiDetached) null else it.mt7601uRxdcCalResult,
                                rxdcCalStatusNote = if (isWifiDetached) null else it.rxdcCalStatusNote,
                                rxdcCalRestoreFailed = if (isWifiDetached) false else it.rxdcCalRestoreFailed,
                                mt7601uPassiveScanResult = if (isWifiDetached) null else it.mt7601uPassiveScanResult,
                                passiveScanStatusNote = if (isWifiDetached) null else it.passiveScanStatusNote,
                                passiveScanRestoreFailed = if (isWifiDetached) false else it.passiveScanRestoreFailed,
                                mt7601uActiveScanResult = if (isWifiDetached) null else it.mt7601uActiveScanResult,
                                activeScanStatusNote = if (isWifiDetached) null else it.activeScanStatusNote,
                                activeScanRestoreFailed = if (isWifiDetached) false else it.activeScanRestoreFailed,
                                mt7601uOpenAuthAssocResult = if (isWifiDetached) null else it.mt7601uOpenAuthAssocResult,
                                openAuthAssocStatusNote = if (isWifiDetached) null else it.openAuthAssocStatusNote,
                                openAuthAssocRestoreFailed = if (isWifiDetached) false else it.openAuthAssocRestoreFailed,
                                mt7601uWpa2HandshakeResult = if (isWifiDetached) null else it.mt7601uWpa2HandshakeResult,
                                wpa2HandshakeStatusNote = if (isWifiDetached) null else it.wpa2HandshakeStatusNote,
                                wpa2HandshakeRestoreFailed = if (isWifiDetached) false else it.wpa2HandshakeRestoreFailed,
                                mt7601uWpa2CompleteResult = if (isWifiDetached) null else it.mt7601uWpa2CompleteResult,
                                wpa2CompleteStatusNote = if (isWifiDetached) null else it.wpa2CompleteStatusNote,
                                wpa2CompleteRestoreFailed = if (isWifiDetached) false else it.wpa2CompleteRestoreFailed,
                                mt7601uDhcpResult = if (isWifiDetached) null else it.mt7601uDhcpResult,
                                dhcpStatusNote = if (isWifiDetached) null else it.dhcpStatusNote,
                                dhcpRestoreFailed = if (isWifiDetached) false else it.dhcpRestoreFailed,
                                mt7601uDhcpPingResult = if (isWifiDetached) null else it.mt7601uDhcpPingResult,
                                dhcpPingStatusNote = if (isWifiDetached) null else it.dhcpPingStatusNote,
                                dhcpPingRestoreFailed = if (isWifiDetached) false else it.dhcpPingRestoreFailed,
                                sessionRestoreFailed = if (isWifiDetached) false else it.sessionRestoreFailed,
                                scannedNetworks = if (isWifiDetached) emptyList() else it.scannedNetworks,
                                selectedNetworkBssid = if (isWifiDetached) null else it.selectedNetworkBssid,
                                firmwareState = if (isWifiDetached) {
                                    it.firmwareState.copy(firmwareRunning = null, lastComReg0Value = null)
                                } else {
                                    it.firmwareState
                                },
                            )
                        }
                        refreshDevices(silent = true)

                        if (device.vendorId == UsbTargetConstants.TARGET_VID &&
                            device.productId == UsbTargetConstants.TARGET_MASS_STORAGE_PID
                        ) {
                            val currentPhase = _uiState.value.phase
                            if (currentPhase is SwitchPhase.Switching || currentPhase is SwitchPhase.AwaitingReenumeration) {
                                appendLog(
                                    LogLevel.STEP,
                                    "148F:2878 detached — waiting for re-enumeration as 148F:7601...",
                                )
                                startReenumerationWatcher()
                            } else if (currentPhase is SwitchPhase.Failed) {
                                appendLog(
                                    LogLevel.STEP,
                                    "148F:2878 detached right after command — checking for 148F:7601 re-enumeration...",
                                )
                                startReenumerationWatcher()
                            }
                        }
                    } else {
                        appendLog(LogLevel.WARN, "USB DETACHED broadcast received")
                        refreshDevices(silent = true)
                    }
                }
            }
        }
    }

    init {
        Mt7601uSessionController.setUiSupervisorAlive(true)
        registerUsbReceiver()
        appendLog(
            LogLevel.INFO,
            "USB Switcher v${BuildConfig.VERSION_NAME} initialized (no root)",
            "Step 1: 148F:2878->148F:7601 | Step 2: Registers | Step 3: Firmware load | Step 4: EEPROM / MAC | Step 5: MCU command | Step 6: MAC init | Step 7: BBP + WCID | Step 8: BBP init | Step 9: RF init | Step 10: Calibration | Step 11: RXDC Cal | Step 12: Passive scan (RX-only) | Step 13: Active scan (1 probe/ch) | Step 14: Open Auth + Assoc (\"Tawhid\") | Step 15a: WPA2 crypto | Step 15b: WPA2 M1-M3 | Step 15c: WPA2 + ARP | Step 16a: DHCP Discover/Offer | Step 16b+16c: DHCP Lease + Ping | Step 17a: Persistent Session | Step 17b: VPN Bridge",
        )
        if (!_uiState.value.isUsbHostSupported) {
            appendLog(
                LogLevel.WARN,
                "FEATURE_USB_HOST is not advertised by PackageManager",
                "USB Host calls will still be attempted if UsbManager is available.",
            )
        }
        AppExitTracker.install(appContext)
        updateActiveStage("App startup")
        startAnrWatchdog()

        // Log previous exit reason if abnormal
        AppExitTracker.lastExitNotice?.let { notice ->
            appendLog(LogLevel.WARN, notice.formatBannerText(), notice.rawDetails)
        }

        // Move blocking disk/Keystore/PackageManager work off the main thread
        viewModelScope.launch(Dispatchers.IO) {
            val initStart = System.currentTimeMillis()
            loadCachedFirmwareOnStartup()
            runCatching { BlocklistManager.maybeAutoUpdateDaily(appContext) }
            val remember = PassphraseKeystore.isRememberEnabled(appContext)
            val vault = if (remember) PassphraseKeystore.loadSavedVault(appContext) else PassphraseKeystore.SavedWifiVault()
            val savedSsids = vault.credentialsBySsid.keys
            val targetSsid = vault.lastSsid?.takeIf { it.isNotBlank() } ?: Mt7601uMgmtFrames.TARGET_SSID
            val decryptedPass = if (remember) {
                vault.credentialsBySsid[targetSsid] ?: PassphraseKeystore.loadDecrypted(appContext).orEmpty()
            } else {
                ""
            }
            val hasSaved = PassphraseKeystore.hasSavedPassphrase(appContext)
            val cachedScan = ScanResultCache.load(appContext, savedSsids)
            val history = DongleHistoryRepository.loadAll(appContext)
            val cleanupReport = ApkUpdateInstaller.cleanupUpdateCacheWithReport(appContext)
            val cacheSize = ApkUpdateInstaller.getUpdateCacheSizeBytes(appContext)
            BlockedAppsStore.ensureInitialized(appContext)
            Mt7601uVpnController.refreshAppsSnapshot(appContext)
            val elapsedMs = System.currentTimeMillis() - initStart

            _uiState.update { st ->
                val mergedSaved = st.savedSsids.ifEmpty { savedSsids }
                st.copy(
                    openAuthAssocTargetSsid = if (st.openAuthAssocTargetSsid == Mt7601uMgmtFrames.TARGET_SSID) targetSsid else st.openAuthAssocTargetSsid,
                    wpa2Passphrase = st.wpa2Passphrase.ifEmpty { decryptedPass },
                    savePassphraseEncrypted = remember,
                    hasSavedEncryptedPassphrase = hasSaved,
                    savedSsids = mergedSaved,
                    dongleHistory = history,
                    scannedNetworks = if (st.scannedNetworks.isEmpty()) cachedScan.networks else st.scannedNetworks,
                    hasCachedScanResults = cachedScan.networks.isNotEmpty(),
                    showRestartScanHint = st.showRestartScanHint || (cachedScan.networks.isNotEmpty() && st.scannedNetworks.isEmpty()),
                    updateState = st.updateState.copy(updateCacheSizeBytes = cacheSize),
                )
            }
            if (cleanupReport.bytesFreed > 0L || cleanupReport.deletedFiles.isNotEmpty()) {
                appendLog(
                    LogLevel.INFO,
                    "Startup APK cache cleanup freed ${ApkUpdateInstaller.formatCacheSizeBytes(cleanupReport.bytesFreed)}",
                    "Deleted: ${cleanupReport.deletedFiles.joinToString(", ")}",
                )
            }
            appendLog(LogLevel.INFO, "Background startup init finished (${elapsedMs}ms)", "cachedNetworks=${cachedScan.networks.size}")
        }

        refreshDevices(silent = false)

        viewModelScope.launch {
            ApkInstallEventBus.events.collect { event ->
                handlePackageInstallerCallback(event)
            }
        }
        if (_uiState.value.updateState.autoCheckEnabled) {
            checkForAppUpdates(manual = false)
        }
        syncQuickConnectStatusFromControllers()
        runStartupInitSequence()

        viewModelScope.launch {
            Mt7601uSessionController.snapshot.collect { snap ->
                _uiState.update { current ->
                    val wifiDev = current.targetWifiDevice
                    val nextPhase = when (snap.state) {
                        SessionConnectionState.CONNECTING,
                        SessionConnectionState.RECONNECTING ->
                            if (wifiDev != null) SwitchPhase.SessionConnecting(wifiDev) else current.phase
                        SessionConnectionState.CONNECTED ->
                            if (wifiDev != null) {
                                SwitchPhase.SessionConnected(
                                    device = wifiDev,
                                    leasedIp = snap.leasedIp,
                                    txRateMbps = snap.currentTxRateMbps ?: 54,
                                )
                            } else {
                                current.phase
                            }
                        SessionConnectionState.DISCONNECTING -> current.phase
                        SessionConnectionState.IDLE -> current.phase
                    }
                    current.copy(
                        sessionSnapshot = snap,
                        sessionStatusNote = if (snap.state != SessionConnectionState.IDLE) {
                            snap.statusText
                        } else {
                            current.sessionStatusNote
                        },
                        phase = nextPhase,
                    )
                }
                syncQuickConnectStatusFromControllers()
            }
        }

        viewModelScope.launch {
            Mt7601uSessionController.lastResult.collect { res ->
                if (res != null) {
                    _uiState.update { current ->
                        current.copy(
                            mt7601uSessionResult = res,
                            sessionRestoreFailed = !res.macSysCtrlVerifiedZero,
                            sessionStatusNote = "${res.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(res.macSysCtrlFinal)} · ${res.elapsedMs / 1000L}s",
                            phase = if (Mt7601uVpnController.isActive()) current.phase else SwitchPhase.SessionCompleted(current.targetWifiDevice, res),
                        )
                    }
                    syncQuickConnectStatusFromControllers()
                }
            }
        }

        viewModelScope.launch {
            Mt7601uVpnController.snapshot.collect { vSnap ->
                val isVpnActiveNow = vSnap.state == VpnBridgeState.ACTIVE || vSnap.state == VpnBridgeState.STARTING
                val needsReconnectNow = VpnAppRoutingStore.needsReconnectToApply(appContext, isVpnActiveNow)
                _uiState.update { current ->
                    val wifiDev = current.targetWifiDevice
                    val nextPhase = when (vSnap.state) {
                        VpnBridgeState.STARTING,
                        VpnBridgeState.ACTIVE,
                        VpnBridgeState.FAIL_CLOSED,
                        VpnBridgeState.STOPPING ->
                            if (wifiDev != null) SwitchPhase.VpnRunning(wifiDev, vSnap.tunAddress) else current.phase
                        VpnBridgeState.IDLE -> current.phase
                    }
                    current.copy(
                        vpnSnapshot = vSnap,
                        vpnStatusNote = if (vSnap.state != VpnBridgeState.IDLE) {
                            vSnap.statusText
                        } else {
                            current.vpnStatusNote
                        },
                        vpnAppRouting = if (current.vpnAppRouting.needsReconnectToApply != needsReconnectNow) {
                            current.vpnAppRouting.copy(needsReconnectToApply = needsReconnectNow)
                        } else {
                            current.vpnAppRouting
                        },
                        phase = nextPhase,
                    )
                }
                syncQuickConnectStatusFromControllers()
            }
        }

        viewModelScope.launch {
            Mt7601uVpnController.lastResult.collect { vRes ->
                if (vRes != null) {
                    _uiState.update { current ->
                        current.copy(
                            mt7601uVpnResult = vRes,
                            vpnStatusNote = vRes.summaryHeadline,
                            phase = if (supervisorInReconnectOrTransition || awaitingUsbReplugResume) {
                                current.phase
                            } else {
                                SwitchPhase.VpnCompleted(current.targetWifiDevice, vRes)
                            },
                        )
                    }
                    syncQuickConnectStatusFromControllers()
                }
            }
        }

        viewModelScope.launch {
            Mt7601uVpnController.appsSnapshot.collect { aSnap ->
                _uiState.update { current ->
                    current.copy(appsSnapshot = aSnap)
                }
            }
        }

        viewModelScope.launch {
            var initialized = false
            Mt7601uSessionController.manualStopSignal.collect { sig ->
                if (!initialized) {
                    initialized = true
                    return@collect
                }
                if (sig > 0L) {
                    handleExternalManualStop("Notification Disconnect")
                }
            }
        }

        viewModelScope.launch {
            var initialized = false
            Mt7601uVpnController.manualStopSignal.collect { sig ->
                if (!initialized) {
                    initialized = true
                    return@collect
                }
                if (sig > 0L) {
                    handleExternalManualStop("VPN Notification/Revoke Stop")
                }
            }
        }
    }

    private fun registerUsbReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(
            appContext,
            usbReceiver,
            filter,
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    fun onUsbIntentReceived(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val device = IntentCompat.getParcelableExtra(
                intent,
                UsbManager.EXTRA_DEVICE,
                UsbDevice::class.java,
            )
            if (device != null) {
                appendLog(
                    LogLevel.INFO,
                    "Activity received USB_DEVICE_ATTACHED: ${formatVidPid(device.vendorId, device.productId)}",
                    device.deviceName,
                )
            }
            refreshDevices(silent = false)
            if (awaitingUsbReplugResume) {
                usbAttachSignalChannel.trySend(Unit)
            }
        }
    }

    fun refreshDevices(silent: Boolean = false) {
        val manager = usbManager
        if (manager == null) {
            appendLog(LogLevel.ERROR, "UsbManager system service unavailable")
            return
        }

        val devices = manager.deviceList.values
            .sortedBy { it.deviceName }
            .map { dev -> dev.toSummary(manager.hasPermission(dev)) }

        val massStorageTarget = devices.firstOrNull { it.isMassStorageTarget }
        val wifiTarget = devices.firstOrNull { it.isWifiTarget }

        val updatedHistory = if (devices.isNotEmpty()) {
            DongleHistoryRepository.recordConnectedDevices(appContext, devices)
        } else {
            DongleHistoryRepository.loadAll(appContext)
        }

        _uiState.update { current ->
            val updatedPhase = when {
                wifiTarget != null && (
                    current.phase is SwitchPhase.Mt7601uInspected ||
                        current.phase is SwitchPhase.InspectingMt7601u ||
                        current.phase is SwitchPhase.UploadingFirmware ||
                        current.phase is SwitchPhase.FirmwareLoaded ||
                        current.phase is SwitchPhase.ReadingEeprom ||
                        current.phase is SwitchPhase.EepromRead ||
                        current.phase is SwitchPhase.TestingMcu ||
                        current.phase is SwitchPhase.McuTested ||
                        current.phase is SwitchPhase.InitializingMac ||
                        current.phase is SwitchPhase.MacInitialized ||
                        current.phase is SwitchPhase.CheckingBbpWcid ||
                        current.phase is SwitchPhase.BbpWcidInitialized ||
                        current.phase is SwitchPhase.InitializingBbp ||
                        current.phase is SwitchPhase.BbpInitialized ||
                        current.phase is SwitchPhase.InitializingRf ||
                        current.phase is SwitchPhase.RfInitialized ||
                        current.phase is SwitchPhase.Calibrating ||
                        current.phase is SwitchPhase.Calibrated ||
                        current.phase is SwitchPhase.RunningRxdcCal ||
                        current.phase is SwitchPhase.RxdcCalibrated ||
                        current.phase is SwitchPhase.ScanningPassive ||
                        current.phase is SwitchPhase.PassiveScanCompleted ||
                        current.phase is SwitchPhase.ScanningActive ||
                        current.phase is SwitchPhase.ActiveScanCompleted ||
                        current.phase is SwitchPhase.RunningOpenAuthAssoc ||
                        current.phase is SwitchPhase.OpenAuthAssocCompleted ||
                        current.phase is SwitchPhase.RunningWpa2Handshake ||
                        current.phase is SwitchPhase.Wpa2HandshakeCompleted ||
                        current.phase is SwitchPhase.RunningWpa2Complete ||
                        current.phase is SwitchPhase.Wpa2CompleteCompleted ||
                        current.phase is SwitchPhase.RunningDhcpDiscover ||
                        current.phase is SwitchPhase.DhcpDiscoverCompleted ||
                        current.phase is SwitchPhase.RunningDhcpPing ||
                        current.phase is SwitchPhase.DhcpPingCompleted ||
                        current.phase is SwitchPhase.SessionConnecting ||
                        current.phase is SwitchPhase.SessionConnected ||
                        current.phase is SwitchPhase.SessionCompleted ||
                        current.phase is SwitchPhase.VpnRunning ||
                        current.phase is SwitchPhase.VpnCompleted
                    ) -> current.phase
                wifiTarget != null -> SwitchPhase.SwitchedToWifi(wifiTarget)
                current.phase is SwitchPhase.SwitchedToWifi ||
                    current.phase is SwitchPhase.Mt7601uInspected ||
                    current.phase is SwitchPhase.FirmwareLoaded ||
                    current.phase is SwitchPhase.EepromRead ||
                    current.phase is SwitchPhase.McuTested ||
                    current.phase is SwitchPhase.MacInitialized ||
                    current.phase is SwitchPhase.BbpWcidInitialized ||
                    current.phase is SwitchPhase.BbpInitialized ||
                    current.phase is SwitchPhase.RfInitialized ||
                    current.phase is SwitchPhase.Calibrated ||
                    current.phase is SwitchPhase.RxdcCalibrated ||
                    current.phase is SwitchPhase.PassiveScanCompleted ||
                    current.phase is SwitchPhase.ActiveScanCompleted ||
                    current.phase is SwitchPhase.OpenAuthAssocCompleted ||
                    current.phase is SwitchPhase.Wpa2HandshakeCompleted ||
                    current.phase is SwitchPhase.Wpa2CompleteCompleted ||
                    current.phase is SwitchPhase.DhcpDiscoverCompleted ||
                    current.phase is SwitchPhase.DhcpPingCompleted ||
                    current.phase is SwitchPhase.SessionConnecting ||
                    current.phase is SwitchPhase.SessionConnected -> SwitchPhase.Idle
                else -> current.phase
            }
            current.copy(
                connectedDevices = devices,
                dongleHistory = updatedHistory,
                targetMassStorageDevice = massStorageTarget,
                targetWifiDevice = wifiTarget,
                mt7601uProbeResult = if (wifiTarget == null) null else current.mt7601uProbeResult,
                mt7601uEepromResult = if (wifiTarget == null) null else current.mt7601uEepromResult,
                mt7601uMcuTestResult = if (wifiTarget == null) null else current.mt7601uMcuTestResult,
                mt7601uMacInitResult = if (wifiTarget == null) null else current.mt7601uMacInitResult,
                mt7601uBbpWcidResult = if (wifiTarget == null) null else current.mt7601uBbpWcidResult,
                mt7601uBbpInitResult = if (wifiTarget == null) null else current.mt7601uBbpInitResult,
                mt7601uRfInitResult = if (wifiTarget == null) null else current.mt7601uRfInitResult,
                mt7601uCalResult = if (wifiTarget == null) null else current.mt7601uCalResult,
                mt7601uRxdcCalResult = if (wifiTarget == null) null else current.mt7601uRxdcCalResult,
                rxdcCalRestoreFailed = if (wifiTarget == null) false else current.rxdcCalRestoreFailed,
                mt7601uPassiveScanResult = if (wifiTarget == null) null else current.mt7601uPassiveScanResult,
                passiveScanStatusNote = if (wifiTarget == null) null else current.passiveScanStatusNote,
                passiveScanRestoreFailed = if (wifiTarget == null) false else current.passiveScanRestoreFailed,
                mt7601uActiveScanResult = if (wifiTarget == null) null else current.mt7601uActiveScanResult,
                activeScanStatusNote = if (wifiTarget == null) null else current.activeScanStatusNote,
                activeScanRestoreFailed = if (wifiTarget == null) false else current.activeScanRestoreFailed,
                mt7601uOpenAuthAssocResult = if (wifiTarget == null) null else current.mt7601uOpenAuthAssocResult,
                openAuthAssocStatusNote = if (wifiTarget == null) null else current.openAuthAssocStatusNote,
                openAuthAssocRestoreFailed = if (wifiTarget == null) false else current.openAuthAssocRestoreFailed,
                mt7601uWpa2HandshakeResult = if (wifiTarget == null) null else current.mt7601uWpa2HandshakeResult,
                wpa2HandshakeStatusNote = if (wifiTarget == null) null else current.wpa2HandshakeStatusNote,
                wpa2HandshakeRestoreFailed = if (wifiTarget == null) false else current.wpa2HandshakeRestoreFailed,
                mt7601uWpa2CompleteResult = if (wifiTarget == null) null else current.mt7601uWpa2CompleteResult,
                wpa2CompleteStatusNote = if (wifiTarget == null) null else current.wpa2CompleteStatusNote,
                wpa2CompleteRestoreFailed = if (wifiTarget == null) false else current.wpa2CompleteRestoreFailed,
                mt7601uDhcpResult = if (wifiTarget == null) null else current.mt7601uDhcpResult,
                dhcpStatusNote = if (wifiTarget == null) null else current.dhcpStatusNote,
                dhcpRestoreFailed = if (wifiTarget == null) false else current.dhcpRestoreFailed,
                mt7601uDhcpPingResult = if (wifiTarget == null) null else current.mt7601uDhcpPingResult,
                dhcpPingStatusNote = if (wifiTarget == null) null else current.dhcpPingStatusNote,
                dhcpPingRestoreFailed = if (wifiTarget == null) false else current.dhcpPingRestoreFailed,
                phase = updatedPhase,
            )
        }

        if (!silent) {
            if (devices.isEmpty()) {
                appendLog(
                    LogLevel.INFO,
                    "USB scan: 0 devices connected",
                    "Plug in 148F:2878 or 148F:7601 via USB OTG.",
                )
            } else {
                val summaryLines = devices.joinToString("\n") { d ->
                    "• ${d.vidPidHex()} (${d.productName ?: "Unknown"}) perm=${d.hasPermission} path=${d.deviceName}"
                }
                appendLog(
                    LogLevel.INFO,
                    "USB scan: ${devices.size} device(s) found",
                    summaryLines,
                )
            }
        }

        triggerOnlineLookupsForUnknownDevices(devices, forceRefresh = false)
        triggerOnlineLookupsForHistory(updatedHistory)
        assessConnectedChipDrivers(manager = manager, summaries = devices, silent = silent)
    }

    private fun assessConnectedChipDrivers(
        manager: UsbManager,
        summaries: List<UsbDeviceSummary>,
        silent: Boolean,
    ) {
        if (summaries.isEmpty()) {
            _uiState.update { it.copy(driverAssessmentsByVidPid = emptyMap()) }
            return
        }
        viewModelScope.launch {
            val assessments = withContext(Dispatchers.IO) {
                val rawMap = manager.deviceList.values.associateBy { it.deviceName }
                val logsSnapshot = _uiState.value.logs
                val lookupSnapshot = _uiState.value.onlineUsbLookupById
                summaries.associate { summary ->
                    val vidPid = summary.vidPidHex().uppercase(Locale.US)
                    val dev = rawMap[summary.deviceName]
                    val online = lookupSnapshot[vidPid]
                    val assessment = ChipDriverRegistry.assessDevice(
                        usbManager = manager,
                        device = dev,
                        summary = summary,
                        onlineState = online,
                        recentLogs = logsSnapshot,
                    )
                    vidPid to assessment
                }
            }
            _uiState.update { cur ->
                val stage1Fail = assessments.values.firstNotNullOfOrNull { a ->
                    a.stage1Result as? ChipStage1Result.Failure
                }
                cur.copy(
                    driverAssessmentsByVidPid = assessments,
                    latestFailureReport = stage1Fail?.failureReport ?: cur.latestFailureReport,
                )
            }
            if (!silent) {
                assessments.values.forEach { assessment ->
                    when (val s1 = assessment.stage1Result) {
                        is ChipStage1Result.Success -> {
                            if (assessment.supportLevel == ChipDriverSupportLevel.STAGE1_STUB) {
                                appendLog(
                                    LogLevel.INFO,
                                    "Stage-1 probe OK (${assessment.vidPid} · ${s1.info.chipName})",
                                    "${s1.info.registerSummary} | ${s1.info.endpointsNote}",
                                )
                            }
                        }
                        is ChipStage1Result.Failure -> {
                            appendLog(
                                LogLevel.WARN,
                                "Stage-1 probe failed (${assessment.vidPid})",
                                s1.errorText,
                            )
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    fun requestUsbPermissionAndProbeDriver(vidPid: String) {
        val manager = usbManager ?: run {
            recordFailureDiagnostic(
                failingItem = "USB Driver Stage-1 ($vidPid)",
                errorText = "UsbManager unavailable",
                domain = DiagnosticDomain.USB_STAGE1,
            )
            return
        }
        val normalized = vidPid.trim().uppercase(Locale.US)
        val device = manager.deviceList.values.firstOrNull {
            formatVidPid(it.vendorId, it.productId).uppercase(Locale.US) == normalized
        } ?: run {
            recordFailureDiagnostic(
                failingItem = "USB Driver Stage-1 ($normalized)",
                errorText = "Device $normalized is not currently attached.",
                domain = DiagnosticDomain.USB_STAGE1,
            )
            return
        }
        if (manager.hasPermission(device)) {
            refreshDevices(silent = false)
            return
        }
        appendLog(LogLevel.STEP, "Requesting USB permission for $normalized Stage-1 probe...")
        requestDevicePermission(device) {
            refreshDevices(silent = false)
        }
    }

    fun deleteDongleHistoryItem(vidPid: String) {
        val remaining = DongleHistoryRepository.deleteEntry(appContext, vidPid)
        _uiState.update { it.copy(dongleHistory = remaining) }
    }

    fun clearDongleHistory() {
        val remaining = DongleHistoryRepository.clearAll(appContext)
        _uiState.update { it.copy(dongleHistory = remaining) }
    }

    fun retryOnlineUsbLookup(vidPid: String) {
        val normalized = vidPid.trim().uppercase(Locale.US)
        val matchingDevice = _uiState.value.connectedDevices.firstOrNull {
            it.vidPidHex().uppercase(Locale.US) == normalized
        }
        val historyEntry = _uiState.value.dongleHistory.firstOrNull {
            it.vidPid.uppercase(Locale.US) == normalized
        }
        val vendorId = matchingDevice?.vendorId ?: historyEntry?.vendorId ?: return
        val productId = matchingDevice?.productId ?: historyEntry?.productId ?: return
        if (DongleChipCatalog.lookupBuiltInChip(vendorId, productId) != null) {
            return
        }
        triggerOnlineLookupForId(vendorId = vendorId, productId = productId, forceRefresh = true)
    }

    private fun triggerOnlineLookupsForHistory(history: List<DongleHistoryEntry>) {
        for (entry in history) {
            if (DongleChipCatalog.lookupBuiltInChip(entry.vendorId, entry.productId) != null) continue
            triggerOnlineLookupForId(entry.vendorId, entry.productId, forceRefresh = false)
        }
    }

    private fun triggerOnlineLookupsForUnknownDevices(
        devices: List<UsbDeviceSummary>,
        forceRefresh: Boolean,
    ) {
        for (dev in devices) {
            if (DongleChipCatalog.lookupBuiltInChip(dev.vendorId, dev.productId) != null) {
                continue
            }
            triggerOnlineLookupForId(dev.vendorId, dev.productId, forceRefresh = forceRefresh)
        }
    }

    private fun triggerOnlineLookupForId(
        vendorId: Int,
        productId: Int,
        forceRefresh: Boolean,
    ) {
        val vidPid = formatVidPid(vendorId, productId).uppercase(Locale.US)
        if (!forceRefresh) {
            val existingState = _uiState.value.onlineUsbLookupById[vidPid]
            if (existingState is OnlineLookupState.Found || existingState is OnlineLookupState.Loading) {
                return
            }
            val cached = UsbIdsLookupRepository.getCachedEntry(appContext, vendorId, productId)
            if (cached != null) {
                _uiState.update { current ->
                    current.copy(
                        onlineUsbLookupById = current.onlineUsbLookupById + (vidPid to OnlineLookupState.Found(cached)),
                    )
                }
                return
            }
        }

        synchronized(onlineLookupInFlight) {
            if (!onlineLookupInFlight.add(vidPid)) return
        }

        _uiState.update { current ->
            current.copy(
                onlineUsbLookupById = current.onlineUsbLookupById + (vidPid to OnlineLookupState.Loading),
            )
        }

        viewModelScope.launch {
            try {
                val result = UsbIdsLookupRepository.lookupVendorProduct(
                    context = appContext,
                    vendorId = vendorId,
                    productId = productId,
                    forceRefresh = forceRefresh,
                )
                _uiState.update { current ->
                    current.copy(
                        onlineUsbLookupById = current.onlineUsbLookupById + (vidPid to result),
                    )
                }
            } finally {
                synchronized(onlineLookupInFlight) {
                    onlineLookupInFlight.remove(vidPid)
                }
            }
        }
    }

    private var startupInitJob: Job? = null

    fun retryStartupInit() {
        runStartupInitSequence()
    }

    fun dismissStartupToHome() {
        startupInitJob?.cancel()
        _uiState.update {
            it.copy(startupInitState = it.startupInitState.copy(completed = true))
        }
    }

    private fun runStartupInitSequence() {
        startupInitJob?.cancel()
        val initialSteps = listOf(
            StartupInitStep(
                id = "usb_host",
                title = "1. USB Host & OTG Controller",
                detail = "Checking Android UsbManager & OTG capability...",
                status = StartupStepStatus.RUNNING,
            ),
            StartupInitStep(
                id = "firmware_asset",
                title = "2. MT7601U Firmware Asset",
                detail = "Validating bundled assets/mt7601u.bin image...",
                status = StartupStepStatus.PENDING,
            ),
            StartupInitStep(
                id = "license_asset",
                title = "3. Firmware License Verification",
                detail = "Loading MediaTek/Ralink redistribution license...",
                status = StartupStepStatus.PENDING,
            ),
            StartupInitStep(
                id = "keystore_vault",
                title = "4. Android Keystore Wi-Fi Vault",
                detail = "Decrypting stored network credentials...",
                status = StartupStepStatus.PENDING,
            ),
            StartupInitStep(
                id = "app_firewall",
                title = "5. Per-App VPN Firewall Store",
                detail = "Initializing BlockedAppsStore & traffic rules...",
                status = StartupStepStatus.PENDING,
            ),
            StartupInitStep(
                id = "chip_catalog",
                title = "6. USB Chip Catalog & History",
                detail = "Loading VID:PID chip table & dongle log...",
                status = StartupStepStatus.PENDING,
            ),
            StartupInitStep(
                id = "usb_scan",
                title = "7. USB Bus Enumeration",
                detail = "Scanning connected USB adapters...",
                status = StartupStepStatus.PENDING,
            ),
            StartupInitStep(
                id = "speed_policy",
                title = "8. TX/RX Aggregation & MTU Policy",
                detail = "Applying low-latency queue & rate defaults...",
                status = StartupStepStatus.PENDING,
            ),
            StartupInitStep(
                id = "notification_bg",
                title = "9. Foreground Service & Channel",
                detail = "Registering notification channel & persistence...",
                status = StartupStepStatus.PENDING,
            ),
            StartupInitStep(
                id = "hardware_probe",
                title = "10. MT7601U Hardware MCU Probe",
                detail = "Inspecting USB radio state (COM_REG0)...",
                status = StartupStepStatus.PENDING,
            ),
            StartupInitStep(
                id = "vpn_bridge",
                title = "11. VPN Interface & Session Check",
                detail = "Verifying Android VpnService readiness...",
                status = StartupStepStatus.PENDING,
            ),
        )
        _uiState.update {
            it.copy(
                startupInitState = StartupInitState(
                    steps = initialSteps,
                    completed = false,
                    hasError = false,
                ),
            )
        }

        startupInitJob = viewModelScope.launch {
            fun updateStep(id: String, status: StartupStepStatus, detail: String) {
                _uiState.update { cur ->
                    val updated = cur.startupInitState.steps.map { s ->
                        if (s.id == id) s.copy(status = status, detail = detail) else s
                    }
                    cur.copy(
                        startupInitState = cur.startupInitState.copy(
                            steps = updated,
                            hasError = updated.any { it.status == StartupStepStatus.ERROR },
                        ),
                    )
                }
            }

            // Step 1: Real USB Host & UsbManager check
            val usbMgr = usbManager
            val hasUsbFeature = _uiState.value.isUsbHostSupported
            if (usbMgr == null) {
                updateStep("usb_host", StartupStepStatus.ERROR, "Android UsbManager system service unavailable")
                return@launch
            }
            updateStep(
                "usb_host",
                StartupStepStatus.DONE,
                if (hasUsbFeature) "UsbManager active · FEATURE_USB_HOST advertised" else "UsbManager active · OTG feature flag unadvertised",
            )

            // Step 2: Real bundled mt7601u.bin load & checksum validation
            updateStep("firmware_asset", StartupStepStatus.RUNNING, "Reading bundled mt7601u.bin from APK assets...")
            val fwResult = withContext(Dispatchers.IO) {
                Mt7601uFirmwareStorage.loadBundledOrCachedFirmware(appContext)
            }
            val fwState = fwResult.getOrNull()
            if (fwState == null) {
                updateStep(
                    "firmware_asset",
                    StartupStepStatus.ERROR,
                    fwResult.exceptionOrNull()?.message ?: "Bundled mt7601u.bin missing or invalid",
                )
                return@launch
            }
            val isBundledSource = fwState.sourceLabel.contains("Bundled", ignoreCase = true)
            _uiState.update {
                it.copy(
                    firmwareState = it.firmwareState.copy(
                        cachedFirmware = fwState,
                        isBundled = isBundledSource,
                        statusNote = "Ready: ${fwState.sourceLabel} (${fwState.image.totalSize} B)",
                    ),
                )
            }
            updateStep(
                "firmware_asset",
                StartupStepStatus.DONE,
                "${fwState.sourceLabel} · ${fwState.image.totalSize} B (ILM ${fwState.image.ilmLen} B + DLM ${fwState.image.dlmLen} B)",
            )

            // Step 3: Real firmware redistribution license asset load
            updateStep("license_asset", StartupStepStatus.RUNNING, "Reading LICENCE.ralink-a-mediatek-company-firmware...")
            val licenseText = withContext(Dispatchers.IO) {
                Mt7601uFirmwareStorage.loadBundledLicenseText(appContext)
            }.orEmpty()
            if (licenseText.isBlank()) {
                updateStep("license_asset", StartupStepStatus.ERROR, "Firmware redistribution license asset missing")
                return@launch
            }
            _uiState.update {
                it.copy(firmwareState = it.firmwareState.copy(bundledLicenseText = licenseText))
            }
            updateStep("license_asset", StartupStepStatus.DONE, "Bundled license verified (${licenseText.length} chars)")

            // Step 4: Real Android Keystore encrypted Wi-Fi credentials vault
            updateStep("keystore_vault", StartupStepStatus.RUNNING, "Unlocking encrypted Wi-Fi credential store...")
            val vaultResult = withContext(Dispatchers.IO) {
                runCatching { PassphraseKeystore.loadSavedVault(appContext) }
            }
            val vault = vaultResult.getOrNull()
            if (vault == null) {
                updateStep(
                    "keystore_vault",
                    StartupStepStatus.ERROR,
                    vaultResult.exceptionOrNull()?.message ?: "Keystore vault initialization failed",
                )
                return@launch
            }
            val savedCredCount = vault.credentialsBySsid.size
            updateStep(
                "keystore_vault",
                StartupStepStatus.DONE,
                "Keystore unlocked · $savedCredCount saved credential(s)",
            )

            // Step 5: Real Per-App Firewall store & UID snapshot
            updateStep("app_firewall", StartupStepStatus.RUNNING, "Loading blocked-app firewall rules...")
            val firewallResult = withContext(Dispatchers.IO) {
                runCatching {
                    BlockedAppsStore.ensureInitialized(appContext)
                    Mt7601uVpnController.refreshAppsSnapshot(appContext)
                    _uiState.value.appsSnapshot.blockedPackages.size
                }
            }
            val blockedCount = firewallResult.getOrNull()
            if (blockedCount == null) {
                updateStep(
                    "app_firewall",
                    StartupStepStatus.ERROR,
                    firewallResult.exceptionOrNull()?.message ?: "Failed to load per-app firewall state",
                )
                return@launch
            }
            updateStep("app_firewall", StartupStepStatus.DONE, "Firewall ready · $blockedCount blocked app(s)")

            // Step 6: Real USB chip lookup database & history load
            updateStep("chip_catalog", StartupStepStatus.RUNNING, "Checking built-in USB Wi-Fi chip table & history...")
            val historyCount = withContext(Dispatchers.IO) {
                runCatching { DongleHistoryRepository.loadAll(appContext).size }.getOrNull()
            }
            if (historyCount == null) {
                updateStep("chip_catalog", StartupStepStatus.ERROR, "Unable to read local dongle history")
                return@launch
            }
            updateStep(
                "chip_catalog",
                StartupStepStatus.DONE,
                "${DongleChipCatalog.totalChipEntriesCount} known USB IDs · $historyCount recorded dongle(s)",
            )

            // Step 7: Real USB bus device enumeration
            updateStep("usb_scan", StartupStepStatus.RUNNING, "Enumerating USB devices on host bus...")
            refreshDevices(silent = true)
            val snapAfterScan = _uiState.value
            val usbScanDetail = when {
                snapAfterScan.targetWifiDevice != null ->
                    "MT7601U Wi-Fi attached (${snapAfterScan.targetWifiDevice.vidPidHex()})"
                snapAfterScan.targetMassStorageDevice != null ->
                    "MT7601U storage mode attached (${snapAfterScan.targetMassStorageDevice.vidPidHex()})"
                snapAfterScan.connectedDevices.isNotEmpty() ->
                    "${snapAfterScan.connectedDevices.size} USB device(s) enumerated"
                else -> "USB bus ready · awaiting dongle plug-in"
            }
            updateStep("usb_scan", StartupStepStatus.DONE, usbScanDetail)

            // Step 8: Real Speed & Aggregation Policy verification
            updateStep("speed_policy", StartupStepStatus.RUNNING, "Verifying default TX/RX aggregation & rate policy...")
            val speedCfg = SpeedDebugController.currentSettings()
            updateStep(
                "speed_policy",
                StartupStepStatus.DONE,
                "HT=${if (speedCfg.htRatesEnabled) "ON" else "OFF"} · TX Agg=${if (speedCfg.txAggregationEnabled) "ON" else "OFF"} · RX Agg=${if (speedCfg.rxAggregationEnabled) "ON" else "OFF"} · MTU=${speedCfg.activeMtu}",
            )

            // Step 9: Real Foreground Notification Channel & persistence prefs
            updateStep("notification_bg", StartupStepStatus.RUNNING, "Configuring notification channel & background mode...")
            val notifOk = runCatching {
                Mt7601uSessionService.ensureNotificationChannel(appContext)
                BackgroundPersistencePrefs.isKeepRunningInBackground(appContext)
            }
            if (notifOk.isFailure) {
                updateStep(
                    "notification_bg",
                    StartupStepStatus.ERROR,
                    notifOk.exceptionOrNull()?.message ?: "Notification channel setup failed",
                )
                return@launch
            }
            val bgMode = if (notifOk.getOrDefault(true)) "Persistent ON" else "Foreground Standard"
            updateStep("notification_bg", StartupStepStatus.DONE, "Channel '${BackgroundPersistencePolicy.NOTIFICATION_CHANNEL_NAME}' · $bgMode")

            // Step 10: Real MT7601U MCU COM_REG0 hardware probe (when permitted Wi-Fi dongle is attached)
            updateStep("hardware_probe", StartupStepStatus.RUNNING, "Probing MT7601U MCU firmware register...")
            val wifiDev = findTargetWifiUsbDevice()
            val probeDetail = when {
                wifiDev != null && usbMgr.hasPermission(wifiDev) -> {
                    val probe = withContext(Dispatchers.IO) {
                        Mt7601uUsbRecoveryHelper.probeAdapterState(usbMgr, wifiDev, ::appendLog)
                    }
                    _uiState.update {
                        it.copy(
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = probe.firmwareRunning,
                                lastComReg0Value = probe.comReg0,
                            ),
                        )
                    }
                    if (probe.firmwareRunning) {
                        "MT7601U MCU running (COM_REG0=1)"
                    } else {
                        "MT7601U ready · awaiting firmware upload on Connect"
                    }
                }
                wifiDev != null -> "MT7601U attached · permission requested on Connect"
                snapAfterScan.targetMassStorageDevice != null -> "MT7601U storage ID 148F:2878 · switches on Connect"
                else -> "Standby · probe runs when MT7601U connects"
            }
            updateStep("hardware_probe", StartupStepStatus.DONE, probeDetail)

            // Step 11: Real VPN consent & active tunnel bridge check
            updateStep("vpn_bridge", StartupStepStatus.RUNNING, "Checking VpnService interface & tunnel bridge...")
            val vpnPrepareIntent = runCatching { VpnService.prepare(appContext) }.getOrNull()
            val vpnActive = Mt7601uVpnController.isActive()
            val dataReady = Mt7601uSessionController.isDataPathReady()
            val vpnDetail = when {
                dataReady && vpnActive ->
                    "Active Wi-Fi + VPN tunnel live (${_uiState.value.sessionSnapshot.ssid ?: "connected"})"
                vpnPrepareIntent == null -> "VPN consent granted · TUN bridge ready"
                else -> "VPN bridge ready · system consent requested on first Connect"
            }
            updateStep("vpn_bridge", StartupStepStatus.DONE, vpnDetail)

            _uiState.update {
                if (!it.startupInitState.hasError) {
                    it.copy(startupInitState = it.startupInitState.copy(completed = true))
                } else {
                    it
                }
            }
        }
    }

    // ==================== STEP 3: FIRMWARE DOWNLOAD, CACHE, PICKER & UPLOAD ====================

    private fun loadCachedFirmwareOnStartup() {
        val licenseText = Mt7601uFirmwareStorage.loadBundledLicenseText(appContext).orEmpty()
        val loaded = Mt7601uFirmwareStorage.loadBundledOrCachedFirmware(appContext)
        loaded.onSuccess { state ->
            val isBundledSource = state.sourceLabel.contains("Bundled", ignoreCase = true)
            _uiState.update {
                it.copy(
                    firmwareState = it.firmwareState.copy(
                        cachedFirmware = state,
                        bundledLicenseText = licenseText,
                        isBundled = isBundledSource,
                        statusNote = "Ready: ${state.sourceLabel} (${state.image.totalSize} B)",
                    ),
                )
            }
            appendLog(
                LogLevel.INFO,
                "Loaded mt7601u.bin automatically (${state.sourceLabel}, ${state.image.totalSize} bytes)",
                formatFirmwareSummary(state),
            )
        }.onFailure { err ->
            _uiState.update {
                it.copy(
                    firmwareState = it.firmwareState.copy(
                        bundledLicenseText = licenseText,
                        statusNote = "Firmware load failed: ${err.message}",
                    ),
                )
            }
            appendLog(
                LogLevel.WARN,
                "Bundled/cached firmware load failed",
                err.message,
            )
        }
    }

    fun updateFirmwareUrl(url: String) {
        Mt7601uFirmwareStorage.saveUrl(appContext, url)
        _uiState.update {
            it.copy(firmwareState = it.firmwareState.copy(downloadUrl = url))
        }
    }

    fun resetFirmwareUrlToDefault() {
        val def = Mt7601uFirmwareStorage.DEFAULT_FIRMWARE_URL
        Mt7601uFirmwareStorage.saveUrl(appContext, def)
        _uiState.update {
            it.copy(firmwareState = it.firmwareState.copy(downloadUrl = def))
        }
        appendLog(LogLevel.INFO, "Reset firmware URL to default linux-firmware path", def)
    }

    fun downloadFirmwareFromUrl() {
        val url = _uiState.value.firmwareState.downloadUrl.trim()
        if (_uiState.value.firmwareState.isDownloading) return

        val existing = Mt7601uFirmwareStorage.loadCachedFirmware(appContext)?.getOrNull()
        if (existing != null) {
            _uiState.update {
                it.copy(
                    firmwareState = it.firmwareState.copy(
                        cachedFirmware = existing,
                        isBundled = false,
                        statusNote = "Kept existing override (${existing.image.totalSize} B) in app storage",
                    ),
                )
            }
            appendLog(
                LogLevel.INFO,
                "Firmware override already in private storage (${existing.image.totalSize} bytes) — keeping without re-download",
                formatFirmwareSummary(existing),
            )
            return
        }

        _uiState.update {
            it.copy(
                firmwareState = it.firmwareState.copy(
                    isDownloading = true,
                    statusNote = "Downloading mt7601u.bin...",
                ),
            )
        }
        appendLog(LogLevel.STEP, "Downloading custom mt7601u.bin override...", url)

        viewModelScope.launch {
            val result = Mt7601uFirmwareStorage.downloadFirmware(appContext, url)
            result.onSuccess { cached ->
                _uiState.update {
                    it.copy(
                        firmwareState = it.firmwareState.copy(
                            isDownloading = false,
                            cachedFirmware = cached,
                            isBundled = false,
                            statusNote = "Saved ${cached.image.totalSize} B override to private storage",
                        ),
                    )
                }
                appendLog(
                    LogLevel.SUCCESS,
                    "Downloaded & verified mt7601u.bin (${cached.image.totalSize} bytes)",
                    formatFirmwareSummary(cached),
                )
            }.onFailure { err ->
                val msg = err.message ?: "Download failed"
                _uiState.update {
                    it.copy(
                        firmwareState = it.firmwareState.copy(
                            isDownloading = false,
                            statusNote = "Download failed: $msg",
                        ),
                    )
                }
                appendLog(
                    LogLevel.ERROR,
                    "Firmware download failed",
                    "$msg\nBundled APK asset mt7601u.bin remains available.",
                )
            }
        }
    }

    fun deleteCachedFirmware() {
        val deleted = Mt7601uFirmwareStorage.deleteCachedFirmware(appContext)
        val bundledFallback = Mt7601uFirmwareStorage.loadBundledOrCachedFirmware(appContext).getOrNull()
        _uiState.update {
            it.copy(
                firmwareState = it.firmwareState.copy(
                    cachedFirmware = bundledFallback,
                    isBundled = bundledFallback != null,
                    firmwareRunning = null,
                    lastComReg0Value = null,
                    statusNote = when {
                        deleted && bundledFallback != null -> "Removed cached override; using bundled mt7601u.bin"
                        deleted -> "Deleted cached mt7601u.bin"
                        bundledFallback != null -> "Using bundled mt7601u.bin (APK asset)"
                        else -> "No cached file to delete"
                    },
                ),
            )
        }
        appendLog(
            LogLevel.INFO,
            if (deleted) "Removed cached mt7601u.bin override (reverted to bundled asset)" else "No cached mt7601u.bin override found",
        )
    }

    fun updateFirmwareChunkSize(bytes: Int) {
        val clamped = bytes.coerceIn(4, Mt7601uProtocol.MCU_FW_URB_MAX_PAYLOAD) and 3.inv()
        _uiState.update {
            it.copy(firmwareState = it.firmwareState.copy(chunkPayloadBytes = clamped))
        }
        val tag = if (clamped == Mt7601uProtocol.MCU_FW_URB_MAX_PAYLOAD) {
            "mcu.c default MCU_FW_URB_MAX_PAYLOAD"
        } else {
            "UNSURE test size <= MCU_FW_URB_MAX_PAYLOAD"
        }
        appendLog(LogLevel.INFO, "Selected FW chunk payload: $clamped B (0x%04X) [$tag]".format(clamped))
    }

    fun setUseUsbRequestUrb(enabled: Boolean) {
        _uiState.update {
            it.copy(firmwareState = it.firmwareState.copy(useUsbRequestUrb = enabled))
        }
        appendLog(
            LogLevel.INFO,
            "Bulk OUT transport [UNSURE]: ${if (enabled) "UsbRequest (URB)" else "bulkTransfer (sync)"}",
        )
    }

    fun setSkipVendorReset(enabled: Boolean) {
        _uiState.update {
            it.copy(firmwareState = it.firmwareState.copy(skipVendorReset = enabled))
        }
        appendLog(
            LogLevel.INFO,
            "MT_VEND_DEV_MODE_RESET [UNSURE]: ${if (enabled) "SKIP enabled" else "Execute per mcu.c"}",
        )
    }

    fun importFirmwareFromUri(uri: Uri) {
        appendLog(LogLevel.STEP, "Importing mt7601u.bin from file picker...", uri.toString())
        viewModelScope.launch {
            val result = Mt7601uFirmwareStorage.importFromUri(appContext, uri)
            result.onSuccess { cached ->
                _uiState.update {
                    it.copy(
                        firmwareState = it.firmwareState.copy(
                            cachedFirmware = cached,
                            isBundled = false,
                            statusNote = "Imported ${cached.image.totalSize} B to private storage",
                        ),
                    )
                }
                appendLog(
                    LogLevel.SUCCESS,
                    "Imported & verified mt7601u.bin (${cached.image.totalSize} bytes)",
                    formatFirmwareSummary(cached),
                )
            }.onFailure { err ->
                val msg = err.message ?: "Import failed"
                _uiState.update {
                    it.copy(
                        firmwareState = it.firmwareState.copy(
                            statusNote = "File error: $msg",
                        ),
                    )
                }
                appendLog(LogLevel.ERROR, "Firmware import failed", msg)
            }
        }
    }

    fun uploadFirmwareToMt7601u() {
        startFirmwareAction(FirmwareRunMode.FULL_UPLOAD)
    }

    fun test0x8000BoundaryDiagnostic() {
        startFirmwareAction(FirmwareRunMode.DIAG_0X8000)
    }

    fun testSplitAt0x8000() {
        startFirmwareAction(FirmwareRunMode.SPLIT_0X8000)
    }

    private fun startFirmwareAction(runMode: FirmwareRunMode) {
        if (_uiState.value.sessionSnapshot.state != SessionConnectionState.IDLE) {
            appendLog(LogLevel.WARN, "Disconnect Step 17a persistent session before running Step 3.")
            return
        }
        val cached = _uiState.value.firmwareState.cachedFirmware
            ?: Mt7601uFirmwareStorage.loadBundledOrCachedFirmware(appContext).getOrNull()?.also { loaded ->
                _uiState.update {
                    it.copy(
                        firmwareState = it.firmwareState.copy(
                            cachedFirmware = loaded,
                            isBundled = loaded.sourceLabel.contains("Bundled", ignoreCase = true),
                            statusNote = "Ready: ${loaded.sourceLabel} (${loaded.image.totalSize} B)",
                        ),
                    )
                }
            }
        if (cached == null) {
            failSwitch(
                message = "No firmware available",
                detail = "Bundled mt7601u.bin missing; tap Download Firmware or Pick File.",
            )
            appendStepSummary(
                step = 3,
                passed = false,
                keyLine2 = "mt7601u.bin not loaded",
                keyLine3 = "COM_REG0=N/A | chunks=0",
                statusLine4 = "Action: Download or Pick mt7601u.bin first",
                errorCode = "NO_FIRMWARE_CACHED",
            )
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(3, false, "UsbManager unavailable", "COM_REG0=N/A", "Aborted", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                message = "MT7601U (148F:7601) not attached",
                detail = "Switch 148F:2878 or plug in 148F:7601 via OTG first.",
            )
            appendStepSummary(
                step = 3,
                passed = false,
                keyLine2 = "Device 148F:7601 not attached",
                keyLine3 = "COM_REG0=N/A | chunks=0",
                statusLine4 = "Action: Run Step 1 or attach 148F:7601",
                errorCode = "DEVICE_NOT_FOUND",
            )
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before firmware upload...")
            requestDevicePermission(device) {
                startFirmwareAction(runMode)
            }
            return
        }

        executeFirmwareUpload(manager, device, cached.image, runMode = runMode)
    }

    fun checkFirmwareRunningStatus() {
        val manager = usbManager ?: return
        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch("MT7601U (148F:7601) not attached", null)
            return
        }
        if (!manager.hasPermission(device)) {
            requestDevicePermission(device) { checkFirmwareRunningStatus() }
            return
        }

        viewModelScope.launch {
            val summary = device.toSummary(true)
            when (
                val outcome = FirmwareLoaderKnownGood.checkFirmwareRunning(
                    manager = manager,
                    device = device,
                    log = ::appendLog,
                )
            ) {
                is FirmwareLoaderKnownGood.FirmwareRunningCheckOutcome.Checked -> {
                    _uiState.update {
                        it.copy(
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = outcome.running,
                                lastComReg0Value = outcome.comReg0Value,
                            ),
                            phase = SwitchPhase.FirmwareLoaded(
                                device = summary,
                                running = outcome.running,
                                comReg0Value = outcome.comReg0Value,
                            ),
                        )
                    }
                }
                is FirmwareLoaderKnownGood.FirmwareRunningCheckOutcome.Failed -> {
                    failSwitch(outcome.message, outcome.detail)
                }
            }
        }
    }

    // ==================== STEP 4: EEPROM / MAC READ (init.c / eeprom.c) ====================

    fun readEepromAndMac() {
        val currentState = _uiState.value
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading
        ) return

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(4, false, "UsbManager unavailable", "MAC=N/A", "Aborted", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            val notRunningMsg = "Run Step 3 first: MT7601U (148F:7601) not attached or firmware not loaded (COM_REG0 != 1)."
            _uiState.update { it.copy(eepromStatusNote = notRunningMsg) }
            failSwitch(
                message = "Run Step 3 first",
                detail = notRunningMsg,
            )
            appendStepSummary(4, false, "148F:7601 not attached", "MAC=N/A | EEPROM=N/A", "Run Step 1 & Step 3 first", "DEVICE_NOT_FOUND")
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val curRegHex = currentState.firmwareState.lastComReg0Value?.let {
                Mt7601uProtocol.formatU32Hex(it)
            } ?: "unknown (not yet loaded)"
            val msg = "Firmware is not running (COM_REG0=$curRegHex != 1). Please run Step 3 first."
            _uiState.update { it.copy(eepromStatusNote = msg) }
            appendLog(LogLevel.WARN, "Step 4 blocked: COM_REG0 != 1 ($curRegHex)", "Run Step 3 first.")
            failSwitch(
                message = "Run Step 3 first (COM_REG0 != 1)",
                detail = msg,
            )
            appendStepSummary(4, false, "Firmware not running (COM_REG0=$curRegHex)", "MAC=N/A | EEPROM=N/A", "Action: Run Step 3 first", "COM_REG0_NOT_1")
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 4...")
            requestDevicePermission(device) {
                readEepromAndMac()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isReadingEeprom = true,
                eepromStatusNote = "Reading EEPROM / MAC via eFuse...",
                phase = SwitchPhase.ReadingEeprom(summary),
            )
        }
        appendLog(
            LogLevel.STEP,
            "Step 4: Read EEPROM / MAC (following Linux mt7601u init.c / eeprom.c)",
            null,
        )

        viewModelScope.launch {
            when (
                val outcome = Mt7601uEepromReader.readEepromAndMac(
                    manager = manager,
                    device = device,
                    log = ::appendLog,
                )
            ) {
                is Mt7601uEepromReader.EepromReadOutcome.Completed -> {
                    val result = outcome.result
                    recordFactoryMacFromEeprom(result)
                    _uiState.update {
                        it.copy(
                            isReadingEeprom = false,
                            mt7601uEepromResult = result,
                            eepromStatusNote = "MAC=${result.macAddress} · EEPROM=0x%02X · FAE=0x%02X".format(
                                result.eepromVersion,
                                result.faeVersion,
                            ),
                            phase = SwitchPhase.EepromRead(summary, result),
                        )
                    }
                    appendStepSummary(
                        step = 4,
                        passed = true,
                        keyLine2 = "MAC=${result.macAddress} | ChipID=0x%04X".format(result.chipId),
                        keyLine3 = "EEPROM=0x%02X | FAE=0x%02X | eFuseSEL=${result.efuseSelPresent}".format(
                            result.eepromVersion,
                            result.faeVersion,
                        ),
                        statusLine4 = "Read ${result.rawBytes.size}B (16 blocks x 16B)",
                        errorCode = "NONE",
                    )
                }

                is Mt7601uEepromReader.EepromReadOutcome.FirmwareNotRunning -> {
                    val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                    _uiState.update {
                        it.copy(
                            isReadingEeprom = false,
                            eepromStatusNote = msg,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = false,
                                lastComReg0Value = outcome.comReg0Value,
                            ),
                        )
                    }
                    failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                    appendStepSummary(4, false, "COM_REG0=$regHex (!= 1)", "MAC=N/A | EEPROM=N/A", "Action: Run Step 3 first", "COM_REG0=$regHex")
                }

                is Mt7601uEepromReader.EepromReadOutcome.ChipNotResponding -> {
                    _uiState.update {
                        it.copy(
                            isReadingEeprom = false,
                            eepromStatusNote = outcome.message,
                        )
                    }
                    failSwitch(
                        message = outcome.message,
                        detail = "Register ${outcome.registerName} (0x%04X) returned ${outcome.returnCode}.".format(
                            outcome.offset,
                        ),
                    )
                    appendStepSummary(
                        step = 4,
                        passed = false,
                        keyLine2 = "Chip not responding at ${outcome.registerName} (0x%04X)".format(outcome.offset),
                        keyLine3 = "MAC=N/A | EEPROM=N/A",
                        statusLine4 = "Action: Unplug/replug dongle and run Steps 1+3",
                        errorCode = "ret=${outcome.returnCode}",
                    )
                }

                is Mt7601uEepromReader.EepromReadOutcome.Failed -> {
                    _uiState.update {
                        it.copy(
                            isReadingEeprom = false,
                            eepromStatusNote = outcome.message,
                        )
                    }
                    failSwitch(outcome.message, outcome.detail)
                    appendStepSummary(4, false, "EEPROM read failed", "MAC=N/A", "Aborted", outcome.message)
                }
            }
        }
    }

    // ==================== STEP 5: MCU COMMAND TEST (mcu.c / dma.h) ====================

    fun runMcuCommandTest() {
        val currentState = _uiState.value
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading
        ) return

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(5, false, "UsbManager unavailable", "CMD=CMD_FUN_SET_OP", "Aborted", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            val notRunningMsg = "Run Step 3 first: MT7601U (148F:7601) not attached or firmware not loaded (COM_REG0 != 1)."
            _uiState.update { it.copy(mcuStatusNote = notRunningMsg) }
            failSwitch(
                message = "Run Step 3 first",
                detail = notRunningMsg,
            )
            appendStepSummary(5, false, "148F:7601 not attached", "CMD=CMD_FUN_SET_OP", "Action: Run Step 1 & Step 3", "DEVICE_NOT_FOUND")
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 5...")
            requestDevicePermission(device) {
                runMcuCommandTest()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isTestingMcu = true,
                mcuStatusNote = "Probing MCU & sending CMD_FUN_SET_OP (Q_SELECT=1) on 0x08...",
                phase = SwitchPhase.TestingMcu(summary),
            )
        }
        appendLog(
            LogLevel.STEP,
            "Step 5: MCU command test (following Linux mt7601u mcu.c / dma.h)",
            null,
        )

        viewModelScope.launch {
            val probe = Mt7601uUsbRecoveryHelper.probeAdapterState(manager, device, ::appendLog)
            if (!probe.firmwareRunning) {
                val curRegHex = probe.comReg0?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                val msg = "Firmware is not running (MT_MCU_COM_REG0=$curRegHex != 1). Please run Step 3 first."
                _uiState.update {
                    it.copy(
                        isTestingMcu = false,
                        mcuStatusNote = msg,
                        firmwareState = it.firmwareState.copy(
                            firmwareRunning = false,
                            lastComReg0Value = probe.comReg0,
                        ),
                    )
                }
                failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                appendStepSummary(5, false, "COM_REG0=$curRegHex (!= 1)", "CMD=CMD_FUN_SET_OP", "Action: Run Step 3", "COM_REG0=$curRegHex")
                return@launch
            }
            _uiState.update {
                it.copy(
                    firmwareState = it.firmwareState.copy(
                        firmwareRunning = true,
                        lastComReg0Value = 1,
                    ),
                )
            }

            val cachedFw = _uiState.value.firmwareState.cachedFirmware
                ?: Mt7601uFirmwareStorage.loadCachedFirmware(appContext)?.getOrNull()
            when (
                val recovery = Mt7601uUsbRecoveryHelper.runMcuTestWithResetRetry(
                    manager = manager,
                    device = device,
                    cachedFirmware = cachedFw?.image,
                    log = ::appendLog,
                )
            ) {
                is Mt7601uUsbRecoveryHelper.McuRecoveryResult.Success -> {
                    val result = recovery.result
                    _uiState.update {
                        it.copy(
                            isTestingMcu = false,
                            mt7601uMcuTestResult = result,
                            mcuStatusNote = "${result.summaryHeadline} (${result.rxBytesCount}B in ${result.elapsedMs}ms)",
                            phase = SwitchPhase.McuTested(summary, result),
                        )
                    }
                    appendStepSummary(
                        step = 5,
                        passed = true,
                        keyLine2 = "${result.summaryHeadline} | tx_seq=${result.seq} rx_seq=${result.parsedRxSeq ?: "N/A"}",
                        keyLine3 = "rx=${result.rxBytesCount}B ret=${result.rxReturnCode} time=${result.elapsedMs}ms evt=${result.parsedEvtType ?: "N/A"}",
                        statusLine4 = if (recovery.resetPerformed) "Q_SELECT=1 recovered after USB reset" else "Q_SELECT=1 on EP 0x08 -> EP 0x85",
                        errorCode = "NONE",
                    )
                }

                is Mt7601uUsbRecoveryHelper.McuRecoveryResult.ReplugRequired -> {
                    _uiState.update {
                        it.copy(
                            isTestingMcu = false,
                            mcuStatusNote = recovery.message,
                        )
                    }
                    failSwitch(
                        message = recovery.message,
                        detail = recovery.detail,
                    )
                    appendStepSummary(5, false, recovery.message, "CMD=CMD_FUN_SET_OP", "Action: ${recovery.message}", recovery.detail)
                }
            }
        }
    }

    // ==================== STEP 6: MAC INIT (init.c / initvals.h / mac.c / dma.c) ====================

    fun initMac() {
        val currentState = _uiState.value
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading
        ) {
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(6, false, "UsbManager unavailable", "MAC=N/A", "Aborted", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            val notRunningMsg = "Run Step 3 first: MT7601U (148F:7601) not attached or firmware not loaded (COM_REG0 != 1)."
            _uiState.update { it.copy(macInitStatusNote = notRunningMsg) }
            failSwitch(
                message = "Run Step 3 first",
                detail = notRunningMsg,
            )
            appendStepSummary(6, false, "148F:7601 not attached", "MAC=N/A", "Action: Run Step 1 & Step 3", "DEVICE_NOT_FOUND")
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val curRegHex = currentState.firmwareState.lastComReg0Value?.let {
                Mt7601uProtocol.formatU32Hex(it)
            } ?: "unknown (not yet loaded)"
            val msg = "Firmware is not running (COM_REG0=$curRegHex != 1). Please run Step 3 first."
            _uiState.update { it.copy(macInitStatusNote = msg) }
            appendLog(LogLevel.WARN, "Step 6 blocked: COM_REG0 != 1 ($curRegHex)", "Run Step 3 first.")
            failSwitch(
                message = "Run Step 3 first (COM_REG0 != 1)",
                detail = msg,
            )
            appendStepSummary(6, false, "Firmware not running (COM_REG0=$curRegHex)", "MAC=N/A", "Action: Run Step 3", "COM_REG0_NOT_1")
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 6...")
            requestDevicePermission(device) {
                initMac()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isInitializingMac = true,
                macInitStatusNote = "Programming MAC address, mac_reg table & RX EP 0x84...",
                phase = SwitchPhase.InitializingMac(summary),
            )
        }
        appendLog(
            LogLevel.STEP,
            "Step 6: MAC init (following Linux mt7601u init.c / initvals.h / mac.c / dma.c)",
            null,
        )

        viewModelScope.launch {
            when (
                val outcome = Mt7601uMacInitializer.initMac(
                    manager = manager,
                    device = device,
                    cachedEeprom = currentState.mt7601uEepromResult,
                    log = ::appendLog,
                )
            ) {
                is Mt7601uMacInitializer.MacInitOutcome.Completed -> {
                    val result = outcome.result
                    _uiState.update {
                        it.copy(
                            isInitializingMac = false,
                            mt7601uEepromResult = it.mt7601uEepromResult ?: outcome.eepromLoaded,
                            mt7601uMacInitResult = result,
                            macInitStatusNote = "${result.summaryHeadline} · ${result.registersWritten} regs · ${result.mismatches.size} diff(s) · EP 0x%02X ready".format(
                                result.rxEndpointAddress,
                            ),
                            phase = SwitchPhase.MacInitialized(summary, result),
                        )
                    }
                    appendStepSummary(
                        step = 6,
                        passed = true,
                        keyLine2 = "MAC=${result.macAddress} | regs=${result.registersWritten} | diffs=${result.mismatches.size}",
                        keyLine3 = "EP_RX=0x%02X (${result.rxMaxPacketSize}B, URB=${result.rxUrbSize}B) USB_DMA_CFG=${Mt7601uProtocol.formatU32Hex(result.usbDmaCfgValue)}".format(result.rxEndpointAddress),
                        statusLine4 = "MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlValue)} (RX/TX/RF=OFF)",
                        errorCode = if (result.mismatches.isEmpty()) "NONE" else "READ_BACK_DIFF(${result.mismatches.size})",
                    )
                }

                is Mt7601uMacInitializer.MacInitOutcome.FirmwareNotRunning -> {
                    val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                    _uiState.update {
                        it.copy(
                            isInitializingMac = false,
                            macInitStatusNote = msg,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = false,
                                lastComReg0Value = outcome.comReg0Value,
                            ),
                        )
                    }
                    failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                    appendStepSummary(6, false, "COM_REG0=$regHex (!= 1)", "MAC=N/A", "Action: Run Step 3", "COM_REG0=$regHex")
                }

                is Mt7601uMacInitializer.MacInitOutcome.FailFastError -> {
                    _uiState.update {
                        it.copy(
                            isInitializingMac = false,
                            macInitStatusNote = outcome.message,
                        )
                    }
                    failSwitch(
                        message = outcome.message,
                        detail = "${outcome.stepOrRegister}: ${outcome.detail}",
                    )
                    appendStepSummary(6, false, "Failed at ${outcome.stepOrRegister}", "MAC init aborted", "Action: Unplug/replug and run Steps 1+3", outcome.detail)
                }
            }
        }
    }

    fun runBbpCheckAndWcidInit() {
        val currentState = _uiState.value
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading
        ) {
            appendLog(LogLevel.WARN, "Another USB operation is already running.")
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Please run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 7 blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(bbpWcidStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            appendStepSummary(7, false, "Firmware not running (COM_REG0 != 1)", "BBP R0: not polled", "Action: Run Step 3 first", "COM_REG0_NOT_1")
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(7, false, "UsbManager unavailable", "BBP R0: not polled", "Aborted", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Step 3 before Step 7.",
            )
            appendStepSummary(7, false, "148F:7601 not connected", "BBP R0: not polled", "Action: Run Step 1 & Step 3", "DEVICE_NOT_FOUND")
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 7...")
            requestDevicePermission(device) {
                runBbpCheckAndWcidInit()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isCheckingBbpWcid = true,
                bbpWcidStatusNote = "Polling BBP R0 & clearing WCID/Key/WCID-attr memory...",
                phase = SwitchPhase.CheckingBbpWcid(summary),
            )
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 7: BBP check + WCID init (auto: serial 0x00030000 -> parallel 0x000B0000 -> reset fallback)",
            null,
        )

        viewModelScope.launch {
            when (
                val outcome = Mt7601uBbpWcidInitializer.runBbpCheckAndWcidInit(
                    manager = manager,
                    device = device,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                )
            ) {
                is Mt7601uBbpWcidInitializer.BbpWcidOutcome.Completed -> {
                    val result = outcome.result
                    _uiState.update {
                        it.copy(
                            isCheckingBbpWcid = false,
                            mt7601uBbpWcidResult = result,
                            bbpWcidStatusNote = "${result.summaryHeadline} · mode=${result.bbpModeUsed} · ${result.totalWordsWritten} words cleared · ${result.mismatches.size} diff(s)",
                            phase = SwitchPhase.BbpWcidInitialized(summary, result),
                        )
                    }
                }

                is Mt7601uBbpWcidInitializer.BbpWcidOutcome.FirmwareNotRunning -> {
                    val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                    _uiState.update {
                        it.copy(
                            isCheckingBbpWcid = false,
                            bbpWcidStatusNote = msg,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = false,
                                lastComReg0Value = outcome.comReg0Value,
                            ),
                        )
                    }
                    failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                }

                is Mt7601uBbpWcidInitializer.BbpWcidOutcome.BbpNotReady -> {
                    _uiState.update {
                        it.copy(
                            isCheckingBbpWcid = false,
                            bbpWcidStatusNote = outcome.message,
                        )
                    }
                    failSwitch(
                        message = outcome.message,
                        detail = "MT_BBP_CSR_CFG (0x101C) R0 remained 0x%02X (%d tries, modes=%s, fallback=%s)".format(
                            outcome.lastR0Value,
                            outcome.attempts,
                            outcome.modesSummary,
                            if (outcome.fallbackResetUsed) "used" else "not used",
                        ),
                    )
                }

                is Mt7601uBbpWcidInitializer.BbpWcidOutcome.FailFastError -> {
                    _uiState.update {
                        it.copy(
                            isCheckingBbpWcid = false,
                            bbpWcidStatusNote = outcome.message,
                        )
                    }
                    failSwitch(
                        message = outcome.message,
                        detail = "${outcome.stepOrRegister}: ${outcome.detail}",
                    )
                }
            }
        }
    }

    fun runBbpInit() {
        val currentState = _uiState.value
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isInitializingRf ||
            currentState.isInitializingBbp ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading
        ) {
            appendLog(LogLevel.WARN, "Another USB operation is already running.")
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Please run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 8 blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(bbpInitStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            appendStepSummary(
                step = 8,
                passed = false,
                keyLine2 = "RegsWritten=0/${Mt7601uBbpInitializer.BBP_INIT_TABLE.size}",
                keyLine3 = "Mismatches=0 | Firmware not running (COM_REG0 != 1)",
                statusLine4 = "BBP_R0=N/A | MAC_SYS_CTRL=N/A",
                errorCode = "COM_REG0_NOT_1",
            )
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(8, false, "RegsWritten=0", "Mismatches=0", "BBP_R0=N/A | MAC_SYS_CTRL=N/A", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Steps 3-7 before Step 8.",
            )
            appendStepSummary(8, false, "RegsWritten=0", "Mismatches=0", "BBP_R0=N/A | MAC_SYS_CTRL=N/A", "DEVICE_NOT_FOUND")
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 8...")
            requestDevicePermission(device) {
                runBbpInit()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isInitializingBbp = true,
                bbpInitStatusNote = "Writing bbp_common_vals + bbp_chip_vals via serial CSR 0x101C...",
                phase = SwitchPhase.InitializingBbp(summary),
            )
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 8: BBP init (following Linux mt7601u initvals.h / init.c via serial CSR)",
            null,
        )

        viewModelScope.launch {
            when (
                val outcome = Mt7601uBbpInitializer.initBbp(
                    manager = manager,
                    device = device,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                )
            ) {
                is Mt7601uBbpInitializer.BbpInitOutcome.Completed -> {
                    val result = outcome.result
                    _uiState.update {
                        it.copy(
                            isInitializingBbp = false,
                            mt7601uBbpInitResult = result,
                            bbpInitStatusNote = "${result.summaryHeadline} · R0=0x%02X · ${result.mismatches.size} mismatch(es) (ignored)".format(
                                result.bbpVersionByte,
                            ),
                            phase = SwitchPhase.BbpInitialized(summary, result),
                        )
                    }
                }

                is Mt7601uBbpInitializer.BbpInitOutcome.FirmwareNotRunning -> {
                    val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                    _uiState.update {
                        it.copy(
                            isInitializingBbp = false,
                            bbpInitStatusNote = msg,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = false,
                                lastComReg0Value = outcome.comReg0Value,
                            ),
                        )
                    }
                    failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                }

                is Mt7601uBbpInitializer.BbpInitOutcome.FailFastError -> {
                    _uiState.update {
                        it.copy(
                            isInitializingBbp = false,
                            bbpInitStatusNote = outcome.message,
                        )
                    }
                    failSwitch(
                        message = outcome.message,
                        detail = "${outcome.stepOrRegister}: ${outcome.detail}",
                    )
                }
            }
        }
    }

    fun runRfInit() {
        val currentState = _uiState.value
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isInitializingRf ||
            currentState.isInitializingBbp ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading
        ) {
            appendLog(LogLevel.WARN, "Another USB operation is already running.")
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Please run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 9 blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(rfInitStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            appendStepSummary(
                step = 9,
                passed = false,
                keyLine2 = "RegsWritten=0/${Mt7601uRfInitializer.TOTAL_RF_INIT_ENTRIES}",
                keyLine3 = "Mismatches=0 | Firmware not running (COM_REG0 != 1)",
                statusLine4 = "BBP_R0=N/A | MAC_SYS_CTRL=N/A",
                errorCode = "COM_REG0_NOT_1",
            )
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(9, false, "RegsWritten=0", "Mismatches=0", "BBP_R0=N/A | MAC_SYS_CTRL=N/A", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Steps 3-8 before Step 9.",
            )
            appendStepSummary(9, false, "RegsWritten=0", "Mismatches=0", "BBP_R0=N/A | MAC_SYS_CTRL=N/A", "DEVICE_NOT_FOUND")
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 9...")
            requestDevicePermission(device) {
                runRfInit()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isInitializingRf = true,
                rfInitStatusNote = "Writing RF B0 R12 + rf_central + rf_channel + rf_vga via MT_RF_CSR_CFG 0x0500...",
                phase = SwitchPhase.InitializingRf(summary),
            )
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 9: RF init (following Linux mt7601u regs.h / phy.c / initvals_phy.h via MT_RF_CSR_CFG 0x0500)",
            null,
        )

        val eepromBytes = currentState.mt7601uEepromResult?.rawBytes
        viewModelScope.launch {
            when (
                val outcome = Mt7601uRfInitializer.initRf(
                    manager = manager,
                    device = device,
                    eepromBytes = eepromBytes,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                )
            ) {
                is Mt7601uRfInitializer.RfInitOutcome.Completed -> {
                    val result = outcome.result
                    _uiState.update {
                        it.copy(
                            isInitializingRf = false,
                            mt7601uRfInitResult = result,
                            rfInitStatusNote = "${result.summaryHeadline} · B0_R12=0x%02X · ${result.mismatches.size} mismatch(es)".format(
                                result.rfFreqOff,
                            ),
                            phase = SwitchPhase.RfInitialized(summary, result),
                        )
                    }
                }

                is Mt7601uRfInitializer.RfInitOutcome.FirmwareNotRunning -> {
                    val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                    _uiState.update {
                        it.copy(
                            isInitializingRf = false,
                            rfInitStatusNote = msg,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = false,
                                lastComReg0Value = outcome.comReg0Value,
                            ),
                        )
                    }
                    failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                }

                is Mt7601uRfInitializer.RfInitOutcome.FailFastError -> {
                    _uiState.update {
                        it.copy(
                            isInitializingRf = false,
                            rfInitStatusNote = outcome.message,
                        )
                    }
                    failSwitch(
                        message = outcome.message,
                        detail = "${outcome.stepOrRegister}: ${outcome.detail}",
                    )
                }
            }
        }
    }

    fun runCalibration() {
        val currentState = _uiState.value
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isCalibrating ||
            currentState.isInitializingRf ||
            currentState.isInitializingBbp ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading
        ) {
            appendLog(LogLevel.WARN, "Another USB operation is already running.")
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Please run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 10 blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(calStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            appendStepSummary(
                step = 10,
                passed = false,
                keyLine2 = "ItemsDone=0/${Mt7601uCalibrator.TOTAL_ACTIVE_ITEMS} (e,k skipped) | FailedItem=FW_COM_REG0",
                keyLine3 = "Firmware not running (COM_REG0 != 1)",
                statusLine4 = "MAC_SYS_CTRL=N/A | BBP_R0=N/A",
                errorCode = "COM_REG0_NOT_1",
            )
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(10, false, "ItemsDone=0 | FailedItem=NO_USB_MANAGER", "UsbManager unavailable", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Steps 3-9 before Step 10.",
            )
            appendStepSummary(10, false, "ItemsDone=0 | FailedItem=DEVICE_NOT_FOUND", "148F:7601 not connected", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", "DEVICE_NOT_FOUND")
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 10...")
            requestDevicePermission(device) {
                runCalibration()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isCalibrating = true,
                calStatusNote = "Running Step 10 calibration (a..n, skipping rxdc_cal e,k)...",
                phase = SwitchPhase.Calibrating(summary),
            )
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 10: Calibration (following Linux mt7601u phy.c/mcu.c/init.c; rxdc_cal e,k skipped; MAC_SYS_CTRL stays 0x00000000)",
            null,
        )

        val eepromBytes = currentState.mt7601uEepromResult?.rawBytes
        viewModelScope.launch {
            when (
                val outcome = Mt7601uCalibrator.runCalibration(
                    manager = manager,
                    device = device,
                    eepromBytes = eepromBytes,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                )
            ) {
                is Mt7601uCalibrator.CalOutcome.Completed -> {
                    val result = outcome.result
                    _uiState.update {
                        it.copy(
                            isCalibrating = false,
                            mt7601uCalResult = result,
                            calStatusNote = "${result.summaryHeadline} · currTemp=${result.currTemp} · BBP_R0=0x%02X".format(
                                result.bbpVersionByte,
                            ),
                            phase = SwitchPhase.Calibrated(summary, result),
                        )
                    }
                }

                is Mt7601uCalibrator.CalOutcome.FirmwareNotRunning -> {
                    val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                    _uiState.update {
                        it.copy(
                            isCalibrating = false,
                            calStatusNote = msg,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = false,
                                lastComReg0Value = outcome.comReg0Value,
                            ),
                        )
                    }
                    failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                }

                is Mt7601uCalibrator.CalOutcome.FailFastError -> {
                    _uiState.update {
                        it.copy(
                            isCalibrating = false,
                            calStatusNote = "${outcome.failedItem}: ${outcome.detail}",
                        )
                    }
                    failSwitch(
                        message = outcome.message,
                        detail = "${outcome.failedItem}: ${outcome.detail}",
                    )
                }
            }
        }
    }

    fun runRxdcCalibration() {
        val currentState = _uiState.value
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isRunningOpenAuthAssoc ||
            currentState.isRunningActiveScan ||
            currentState.isRunningPassiveScan ||
            currentState.isRunningRxdcCal ||
            currentState.isCalibrating ||
            currentState.isInitializingRf ||
            currentState.isInitializingBbp ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading ||
            currentState.runAllState.isRunning
        ) {
            appendLog(LogLevel.WARN, "Another USB operation is already running.")
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Please run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 11 blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(rxdcCalStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            appendStepSummary(
                step = 11,
                passed = false,
                keyLine2 = "CallsRan=none | Items=0/${Mt7601uRxdcCalibrator.TOTAL_INIT_CAL_ITEMS}",
                keyLine3 = "Polls(e=N/A/20, k=N/A/20) | Firmware not running",
                statusLine4 = "MAC_SYS_CTRL=N/A | BBP_R0=N/A",
                errorCode = "COM_REG0_NOT_1",
            )
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(11, false, "CallsRan=none | Items=0", "UsbManager unavailable", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Steps 3-9 before Step 11.",
            )
            appendStepSummary(11, false, "CallsRan=none | Items=0", "148F:7601 not connected", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", "DEVICE_NOT_FOUND")
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 11...")
            requestDevicePermission(device) {
                runRxdcCalibration()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isRunningRxdcCal = true,
                rxdcCalRestoreFailed = false,
                rxdcCalStatusNote = "Running Step 11 rxdc_cal + full Linux init_cal (e,k active)...",
                phase = SwitchPhase.RunningRxdcCal(summary),
            )
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 11: RXDC Calibration (Linux mt7601u_rxdc_cal e,k active + full init_cal a..n; ENABLE_RX=0x00000008 only in rxdc_cal)",
            null,
        )

        val eepromBytes = currentState.mt7601uEepromResult?.rawBytes
        viewModelScope.launch {
            try {
                when (
                    val outcome = Mt7601uRxdcCalibrator.runRxdcCalibration(
                        manager = manager,
                        device = device,
                        eepromBytes = eepromBytes,
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                        onMacRestoreCriticalError = { critMsg ->
                            _uiState.update { st ->
                                st.copy(
                                    rxdcCalRestoreFailed = true,
                                    rxdcCalStatusNote = critMsg,
                                )
                            }
                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                        },
                    )
                ) {
                    is Mt7601uRxdcCalibrator.RxdcCalOutcome.Completed -> {
                        val result = outcome.result
                        _uiState.update {
                            it.copy(
                                isRunningRxdcCal = false,
                                rxdcCalRestoreFailed = false,
                                mt7601uRxdcCalResult = result,
                                rxdcCalStatusNote = "${result.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)} · BBP_R0=0x%02X".format(
                                    result.bbpVersionByte,
                                ),
                                phase = SwitchPhase.RxdcCalibrated(summary, result),
                            )
                        }
                    }

                    is Mt7601uRxdcCalibrator.RxdcCalOutcome.FirmwareNotRunning -> {
                        val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                        _uiState.update {
                            it.copy(
                                isRunningRxdcCal = false,
                                rxdcCalStatusNote = msg,
                                firmwareState = it.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = outcome.comReg0Value,
                                ),
                            )
                        }
                        failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                    }

                    is Mt7601uRxdcCalibrator.RxdcCalOutcome.FailFastError -> {
                        val critMsg = if (outcome.restoreFailed) {
                            val macStr = outcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${outcome.detail}"
                        } else {
                            "${outcome.failedItem}: ${outcome.detail}"
                        }
                        _uiState.update {
                            it.copy(
                                isRunningRxdcCal = false,
                                rxdcCalRestoreFailed = outcome.restoreFailed,
                                rxdcCalStatusNote = critMsg,
                            )
                        }
                        failSwitch(
                            message = if (outcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else outcome.message,
                            detail = critMsg,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                _uiState.update {
                    it.copy(
                        isRunningRxdcCal = false,
                        rxdcCalStatusNote = "Step 11 cancelled (MAC_SYS_CTRL restored to 0x00000000).",
                    )
                }
                throw ce
            }
        }
    }

    fun runPassiveScan() {
        val currentState = _uiState.value
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isRunningOpenAuthAssoc ||
            currentState.isRunningActiveScan ||
            currentState.isRunningPassiveScan ||
            currentState.isRunningRxdcCal ||
            currentState.isCalibrating ||
            currentState.isInitializingRf ||
            currentState.isInitializingBbp ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading ||
            currentState.runAllState.isRunning
        ) {
            appendLog(LogLevel.WARN, "Another USB operation is already running.")
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Please run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 12 blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(passiveScanStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            appendStepSummary(
                step = 12,
                passed = false,
                keyLine2 = "Channels=1,6,11 | Frames=0 | Beacons=0",
                keyLine3 = "Networks=0 | Firmware not running",
                statusLine4 = "MAC_SYS_CTRL=N/A | RX_FILTR=N/A | BBP_R0=N/A",
                errorCode = "COM_REG0_NOT_1",
            )
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(12, false, "Channels=1,6,11 | Frames=0 | Beacons=0", "UsbManager unavailable", "MAC_SYS_CTRL=N/A | RX_FILTR=N/A | BBP_R0=N/A", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Steps 3-11 before Step 12.",
            )
            appendStepSummary(12, false, "Channels=1,6,11 | Frames=0 | Beacons=0", "148F:7601 not connected", "MAC_SYS_CTRL=N/A | RX_FILTR=N/A | BBP_R0=N/A", "DEVICE_NOT_FOUND")
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 12...")
            requestDevicePermission(device) {
                runPassiveScan()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isRunningPassiveScan = true,
                passiveScanRestoreFailed = false,
                passiveScanStatusNote = "Running Step 12 passive scan (ch 1..13; listen-only, NO TX)...",
                phase = SwitchPhase.ScanningPassive(summary),
            )
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 12: Passive Scan (RX-only ch 1..13; EP 0x84; NO TX)",
            null,
        )

        val eepromBytes = currentState.mt7601uEepromResult?.rawBytes
        viewModelScope.launch {
            try {
                when (
                    val outcome = Mt7601uPassiveScanner.runPassiveScan(
                        manager = manager,
                        device = device,
                        eepromBytes = eepromBytes,
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                        onMacRestoreCriticalError = { critMsg ->
                            _uiState.update { st ->
                                st.copy(
                                    passiveScanRestoreFailed = true,
                                    passiveScanStatusNote = critMsg,
                                )
                            }
                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                        },
                    )
                ) {
                    is Mt7601uPassiveScanner.PassiveScanOutcome.Completed -> {
                        val result = outcome.result
                        _uiState.update {
                            it.copy(
                                isRunningPassiveScan = false,
                                passiveScanRestoreFailed = false,
                                mt7601uPassiveScanResult = result,
                                scannedNetworks = WifiNetworkListMerger.merge(
                                    passiveResult = result,
                                    activeResult = it.mt7601uActiveScanResult,
                                    savedSsids = it.savedSsids,
                                ),
                                passiveScanStatusNote = "${result.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)} · ${result.elapsedMs}ms",
                                phase = SwitchPhase.PassiveScanCompleted(summary, result),
                            )
                        }
                    }

                    is Mt7601uPassiveScanner.PassiveScanOutcome.FirmwareNotRunning -> {
                        val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                        _uiState.update {
                            it.copy(
                                isRunningPassiveScan = false,
                                passiveScanStatusNote = msg,
                                firmwareState = it.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = outcome.comReg0Value,
                                ),
                            )
                        }
                        failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                    }

                    is Mt7601uPassiveScanner.PassiveScanOutcome.FailFastError -> {
                        val critMsg = if (outcome.restoreFailed) {
                            val macStr = outcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${outcome.detail}"
                        } else {
                            "${outcome.stage}: ${outcome.detail}"
                        }
                        _uiState.update {
                            it.copy(
                                isRunningPassiveScan = false,
                                passiveScanRestoreFailed = outcome.restoreFailed,
                                mt7601uPassiveScanResult = outcome.partialResult ?: it.mt7601uPassiveScanResult,
                                passiveScanStatusNote = critMsg,
                            )
                        }
                        failSwitch(
                            message = if (outcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else outcome.message,
                            detail = critMsg,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                _uiState.update {
                    it.copy(
                        isRunningPassiveScan = false,
                        passiveScanStatusNote = "Step 12 cancelled (MAC_SYS_CTRL restored to 0x00000000).",
                    )
                }
                throw ce
            }
        }
    }

    fun runActiveScan() {
        val currentState = _uiState.value
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isRunningOpenAuthAssoc ||
            currentState.isRunningActiveScan ||
            currentState.isRunningPassiveScan ||
            currentState.isRunningRxdcCal ||
            currentState.isCalibrating ||
            currentState.isInitializingRf ||
            currentState.isInitializingBbp ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading ||
            currentState.runAllState.isRunning
        ) {
            appendLog(LogLevel.WARN, "Another USB operation is already running.")
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Please run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 13 blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(activeScanStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            appendStepSummary(
                step = 13,
                passed = false,
                keyLine2 = "Channels=1,6,11 | ProbesSent=0 | Responses=0",
                keyLine3 = "Responders=0 | Firmware not running",
                statusLine4 = "MAC_SYS_CTRL=N/A | EP_TX=N/A | BBP_R0=N/A",
                errorCode = "COM_REG0_NOT_1",
            )
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(13, false, "Channels=1,6,11 | ProbesSent=0 | Responses=0", "UsbManager unavailable", "MAC_SYS_CTRL=N/A | EP_TX=N/A | BBP_R0=N/A", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Steps 3-11 before Step 13.",
            )
            appendStepSummary(13, false, "Channels=1,6,11 | ProbesSent=0 | Responses=0", "148F:7601 not connected", "MAC_SYS_CTRL=N/A | EP_TX=N/A | BBP_R0=N/A", "DEVICE_NOT_FOUND")
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 13...")
            requestDevicePermission(device) {
                runActiveScan()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isRunningActiveScan = true,
                activeScanRestoreFailed = false,
                activeScanStatusNote = "Running Step 13 active scan (${Mt7601uActiveScanner.MAX_PROBES_PER_CHANNEL} probes/ch on 1..13; ${Mt7601uActiveScanner.MAX_PROBES_TOTAL} probes max)...",
                phase = SwitchPhase.ScanningActive(summary),
            )
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 13: Active Scan (${Mt7601uActiveScanner.MAX_PROBES_PER_CHANNEL} Probe Req/ch 1..13 -> ${Mt7601uActiveScanner.MAX_PROBES_TOTAL} total max; out_eps[4]; EP 0x84 RX)",
            null,
        )

        val eepromBytes = currentState.mt7601uEepromResult?.rawBytes
        viewModelScope.launch {
            try {
                when (
                    val outcome = Mt7601uActiveScanner.runActiveScan(
                        manager = manager,
                        device = device,
                        eepromBytes = eepromBytes,
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                        onMacRestoreCriticalError = { critMsg ->
                            _uiState.update { st ->
                                st.copy(
                                    activeScanRestoreFailed = true,
                                    activeScanStatusNote = critMsg,
                                )
                            }
                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                        },
                    )
                ) {
                    is Mt7601uActiveScanner.ActiveScanOutcome.Completed -> {
                        val result = outcome.result
                        _uiState.update {
                            it.copy(
                                isRunningActiveScan = false,
                                activeScanRestoreFailed = false,
                                mt7601uActiveScanResult = result,
                                scannedNetworks = WifiNetworkListMerger.merge(
                                    passiveResult = it.mt7601uPassiveScanResult,
                                    activeResult = result,
                                    savedSsids = it.savedSsids,
                                ),
                                activeScanStatusNote = "${result.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)} · ${result.elapsedMs}ms",
                                phase = SwitchPhase.ActiveScanCompleted(summary, result),
                            )
                        }
                    }

                    is Mt7601uActiveScanner.ActiveScanOutcome.FirmwareNotRunning -> {
                        val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                        _uiState.update {
                            it.copy(
                                isRunningActiveScan = false,
                                activeScanStatusNote = msg,
                                firmwareState = it.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = outcome.comReg0Value,
                                ),
                            )
                        }
                        failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                    }

                    is Mt7601uActiveScanner.ActiveScanOutcome.FailFastError -> {
                        val critMsg = if (outcome.restoreFailed) {
                            val macStr = outcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${outcome.detail}"
                        } else {
                            "${outcome.stage}: ${outcome.detail}"
                        }
                        _uiState.update {
                            it.copy(
                                isRunningActiveScan = false,
                                activeScanRestoreFailed = outcome.restoreFailed,
                                mt7601uActiveScanResult = outcome.partialResult ?: it.mt7601uActiveScanResult,
                                activeScanStatusNote = critMsg,
                            )
                        }
                        failSwitch(
                            message = if (outcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else outcome.message,
                            detail = critMsg,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                _uiState.update {
                    it.copy(
                        isRunningActiveScan = false,
                        activeScanStatusNote = "Step 13 cancelled (MAC_SYS_CTRL restored to 0x00000000).",
                    )
                }
                throw ce
            }
        }
    }

    fun updateTargetSsid(ssid: String) {
        val current = _uiState.value
        val trimmed = ssid.trim()
        val matchedSaved = if (current.savePassphraseEncrypted && trimmed.isNotEmpty()) {
            PassphraseKeystore.getSavedPassphrase(appContext, trimmed)
        } else {
            null
        }
        val matchedScanned = current.scannedNetworks.firstOrNull { it.ssid == trimmed }
        _uiState.update {
            it.copy(
                openAuthAssocTargetSsid = ssid,
                selectedNetworkBssid = matchedScanned?.bssid,
                selectedNetworkIsSecured = matchedScanned?.isSecured,
                wpa2Passphrase = matchedSaved ?: if (it.openAuthAssocTargetSsid.trim() != trimmed && it.selectedNetworkBssid != null) "" else it.wpa2Passphrase,
            )
        }
    }

    fun runOpenAuthAssoc() {
        val currentState = _uiState.value
        val targetSsid = currentState.openAuthAssocTargetSsid
        val trimmedTarget = targetSsid.trim()
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isRunningWpa2Handshake ||
            currentState.isRunningOpenAuthAssoc ||
            currentState.isRunningActiveScan ||
            currentState.isRunningPassiveScan ||
            currentState.isRunningRxdcCal ||
            currentState.isCalibrating ||
            currentState.isInitializingRf ||
            currentState.isInitializingBbp ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading ||
            currentState.runAllState.isRunning
        ) {
            appendLog(LogLevel.WARN, "Another USB operation is already running.")
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Please run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 14 blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(openAuthAssocStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            appendStepSummary(
                step = 14,
                passed = false,
                keyLine2 = "Target=$trimmedTarget | Found=false",
                keyLine3 = "Auth=N/A | Assoc=N/A | Firmware not running",
                statusLine4 = "MAC_SYS_CTRL=N/A | BBP_R0=N/A",
                errorCode = "COM_REG0_NOT_1",
            )
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(14, false, "Target=$trimmedTarget | Found=false", "UsbManager unavailable", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Steps 3-11 before Step 14.",
            )
            appendStepSummary(14, false, "Target=$trimmedTarget | Found=false", "148F:7601 not connected", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", "DEVICE_NOT_FOUND")
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 14...")
            requestDevicePermission(device) {
                runOpenAuthAssoc()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isRunningOpenAuthAssoc = true,
                openAuthAssocRestoreFailed = false,
                openAuthAssocStatusNote = "Running Step 14 Open Auth + Assoc with \"$trimmedTarget\" (no HT Caps, <10s)...",
                phase = SwitchPhase.RunningOpenAuthAssoc(summary),
            )
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 14: Open Auth + Assoc with \"$trimmedTarget\" (scan ch 1,6,11; max 3 tries/frame; NO HT Caps; Deauth reason 3)",
            null,
        )

        val eepromBytes = currentState.mt7601uEepromResult?.rawBytes
        viewModelScope.launch {
            try {
                when (
                    val outcome = Mt7601uOpenAuthenticator.runOpenAuthAndAssoc(
                        manager = manager,
                        device = device,
                        eepromBytes = eepromBytes,
                        targetSsid = targetSsid,
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                        onMacRestoreCriticalError = { critMsg ->
                            _uiState.update { st ->
                                st.copy(
                                    openAuthAssocRestoreFailed = true,
                                    openAuthAssocStatusNote = critMsg,
                                )
                            }
                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                        },
                    )
                ) {
                    is Mt7601uOpenAuthenticator.OpenAuthAssocOutcome.Completed -> {
                        val result = outcome.result
                        _uiState.update {
                            it.copy(
                                isRunningOpenAuthAssoc = false,
                                openAuthAssocRestoreFailed = false,
                                mt7601uOpenAuthAssocResult = result,
                                openAuthAssocStatusNote = "${result.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)} · ${result.elapsedMs}ms",
                                phase = SwitchPhase.OpenAuthAssocCompleted(summary, result),
                            )
                        }
                    }

                    is Mt7601uOpenAuthenticator.OpenAuthAssocOutcome.FirmwareNotRunning -> {
                        val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                        _uiState.update {
                            it.copy(
                                isRunningOpenAuthAssoc = false,
                                openAuthAssocStatusNote = msg,
                                firmwareState = it.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = outcome.comReg0Value,
                                ),
                            )
                        }
                        failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                    }

                    is Mt7601uOpenAuthenticator.OpenAuthAssocOutcome.FailFastError -> {
                        val critMsg = if (outcome.restoreFailed) {
                            val macStr = outcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${outcome.detail}"
                        } else {
                            "${outcome.stage}: ${outcome.detail}"
                        }
                        _uiState.update {
                            it.copy(
                                isRunningOpenAuthAssoc = false,
                                openAuthAssocRestoreFailed = outcome.restoreFailed,
                                mt7601uOpenAuthAssocResult = outcome.partialResult ?: it.mt7601uOpenAuthAssocResult,
                                openAuthAssocStatusNote = critMsg,
                            )
                        }
                        failSwitch(
                            message = if (outcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else outcome.message,
                            detail = critMsg,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                _uiState.update {
                    it.copy(
                        isRunningOpenAuthAssoc = false,
                        openAuthAssocStatusNote = "Step 14 cancelled (MAC_SYS_CTRL restored to 0x00000000).",
                    )
                }
                throw ce
            }
        }
    }

    fun runWpa2CryptoSelfTest() {
        viewModelScope.launch {
            val result = withContext(Dispatchers.Default) {
                Mt7601uWpa2Crypto.runSelfTest()
            }
            _uiState.update { it.copy(wpa2CryptoSelfTestResult = result) }
            val detail = result.checks.joinToString("\n") { check ->
                "${if (check.passed) "PASS" else "FAIL"}: ${check.name} (${check.detail})"
            }
            appendLog(
                level = if (result.allPassed) LogLevel.SUCCESS else LogLevel.ERROR,
                title = "Step 15a WPA2 crypto self-test: ${result.summaryHeadline}",
                detail = detail,
            )
        }
    }

    fun updateWpa2Passphrase(passphrase: String) {
        // Memory or AES-GCM AndroidKeyStore only: NEVER log passphrase or its contents
        val currentState = _uiState.value
        val currentSsid = currentState.openAuthAssocTargetSsid.trim()
        val savedNow = if (currentState.savePassphraseEncrypted) {
            PassphraseKeystore.saveEncrypted(appContext, passphrase)
            if (currentSsid.isNotEmpty()) {
                PassphraseKeystore.saveNetworkCredentials(appContext, currentSsid, passphrase)
            }
            PassphraseKeystore.hasSavedPassphrase(appContext)
        } else {
            currentState.hasSavedEncryptedPassphrase
        }
        val updatedSavedSsids = if (currentState.savePassphraseEncrypted) {
            PassphraseKeystore.getSavedSsids(appContext)
        } else {
            emptySet()
        }
        _uiState.update {
            it.copy(
                wpa2Passphrase = passphrase,
                hasSavedEncryptedPassphrase = savedNow,
                savedSsids = updatedSavedSsids,
                scannedNetworks = WifiNetworkListMerger.merge(
                    passiveResult = it.mt7601uPassiveScanResult,
                    activeResult = it.mt7601uActiveScanResult,
                    savedSsids = updatedSavedSsids,
                ),
            )
        }
    }

    fun setSavePassphraseEncrypted(enabled: Boolean) {
        PassphraseKeystore.setRememberEnabled(appContext, enabled)
        val currentSsid = _uiState.value.openAuthAssocTargetSsid.trim()
        val hasSaved = if (enabled) {
            val currentPass = _uiState.value.wpa2Passphrase
            if (currentPass.isNotEmpty()) {
                PassphraseKeystore.saveEncrypted(appContext, currentPass)
                if (currentSsid.isNotEmpty()) {
                    PassphraseKeystore.saveNetworkCredentials(appContext, currentSsid, currentPass)
                }
            }
            PassphraseKeystore.hasSavedPassphrase(appContext)
        } else {
            false
        }
        val updatedSavedSsids = if (enabled) PassphraseKeystore.getSavedSsids(appContext) else emptySet()
        _uiState.update {
            it.copy(
                savePassphraseEncrypted = enabled,
                hasSavedEncryptedPassphrase = hasSaved,
                savedSsids = updatedSavedSsids,
                scannedNetworks = WifiNetworkListMerger.merge(
                    passiveResult = it.mt7601uPassiveScanResult,
                    activeResult = it.mt7601uActiveScanResult,
                    savedSsids = updatedSavedSsids,
                ),
            )
        }
    }

    fun runWpa2Handshake() {
        val currentState = _uiState.value
        val targetSsid = currentState.openAuthAssocTargetSsid
        val trimmedTarget = targetSsid.trim()
        val passphrase = currentState.wpa2Passphrase
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isRunningWpa2Handshake ||
            currentState.isRunningOpenAuthAssoc ||
            currentState.isRunningActiveScan ||
            currentState.isRunningPassiveScan ||
            currentState.isRunningRxdcCal ||
            currentState.isCalibrating ||
            currentState.isInitializingRf ||
            currentState.isInitializingBbp ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading ||
            currentState.runAllState.isRunning
        ) {
            appendLog(LogLevel.WARN, "Another USB operation is already running.")
            return
        }

        if (passphrase.isEmpty()) {
            val msg = "Enter WPA2 passphrase first (held in memory only)."
            _uiState.update { it.copy(wpa2HandshakeStatusNote = msg) }
            appendLog(LogLevel.WARN, "Step 15b blocked: passphrase empty", msg)
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Please run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 15b blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(wpa2HandshakeStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            appendStepSummary(
                step = 15,
                passed = false,
                keyLine2 = "Target=$trimmedTarget | Found=false",
                keyLine3 = "M1=no | M2=no | M3=no | M3 MIC N/A",
                statusLine4 = "MAC_SYS_CTRL=N/A | Firmware not running",
                errorCode = "COM_REG0_NOT_1",
            )
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(15, false, "Target=$trimmedTarget | Found=false", "UsbManager unavailable", "MAC_SYS_CTRL=N/A", "NO_USB_MANAGER")
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Steps 3-11 before Step 15b.",
            )
            appendStepSummary(15, false, "Target=$trimmedTarget | Found=false", "148F:7601 not connected", "MAC_SYS_CTRL=N/A", "DEVICE_NOT_FOUND")
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 15b...")
            requestDevicePermission(device) {
                runWpa2Handshake()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isRunningWpa2Handshake = true,
                wpa2HandshakeRestoreFailed = false,
                wpa2HandshakeStatusNote = "Running Step 15b WPA2 handshake with \"$trimmedTarget\" (<10s)...",
                phase = SwitchPhase.RunningWpa2Handshake(summary),
            )
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 15b: WPA2-PSK Handshake with \"$trimmedTarget\" (passphrase len=${passphrase.length}; M1->M2 on out_eps[4]->M3 MIC)",
            null,
        )

        val eepromBytes = currentState.mt7601uEepromResult?.rawBytes
        viewModelScope.launch {
            try {
                when (
                    val outcome = Mt7601uWpa2Authenticator.runWpa2Handshake(
                        manager = manager,
                        device = device,
                        eepromBytes = eepromBytes,
                        targetSsid = targetSsid,
                        passphrase = passphrase,
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                        onMacRestoreCriticalError = { critMsg ->
                            _uiState.update { st ->
                                st.copy(
                                    wpa2HandshakeRestoreFailed = true,
                                    wpa2HandshakeStatusNote = critMsg,
                                )
                            }
                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                        },
                    )
                ) {
                    is Mt7601uWpa2Authenticator.Wpa2HandshakeOutcome.Completed -> {
                        val result = outcome.result
                        _uiState.update {
                            it.copy(
                                isRunningWpa2Handshake = false,
                                wpa2HandshakeRestoreFailed = false,
                                mt7601uWpa2HandshakeResult = result,
                                wpa2HandshakeStatusNote = "${result.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)} · ${result.elapsedMs}ms",
                                phase = SwitchPhase.Wpa2HandshakeCompleted(summary, result),
                            )
                        }
                    }

                    is Mt7601uWpa2Authenticator.Wpa2HandshakeOutcome.FirmwareNotRunning -> {
                        val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                        _uiState.update {
                            it.copy(
                                isRunningWpa2Handshake = false,
                                wpa2HandshakeStatusNote = msg,
                                firmwareState = it.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = outcome.comReg0Value,
                                ),
                            )
                        }
                        failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                    }

                    is Mt7601uWpa2Authenticator.Wpa2HandshakeOutcome.FailFastError -> {
                        val critMsg = if (outcome.restoreFailed) {
                            val macStr = outcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${outcome.detail}"
                        } else {
                            "${outcome.stage}: ${outcome.detail}"
                        }
                        _uiState.update {
                            it.copy(
                                isRunningWpa2Handshake = false,
                                wpa2HandshakeRestoreFailed = outcome.restoreFailed,
                                mt7601uWpa2HandshakeResult = outcome.partialResult ?: it.mt7601uWpa2HandshakeResult,
                                wpa2HandshakeStatusNote = critMsg,
                            )
                        }
                        failSwitch(
                            message = if (outcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else outcome.message,
                            detail = critMsg,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                _uiState.update {
                    it.copy(
                        isRunningWpa2Handshake = false,
                        wpa2HandshakeStatusNote = "Step 15b cancelled (MAC_SYS_CTRL restored to 0x00000000).",
                    )
                }
                throw ce
            }
        }
    }

    fun updateWpa2RouterIp(ip: String) {
        _uiState.update { it.copy(wpa2RouterIp = ip) }
    }

    fun updateWpa2ClientIp(ip: String) {
        _uiState.update { it.copy(wpa2ClientIp = ip) }
    }

    fun runWpa2Complete() {
        val currentState = _uiState.value
        val targetSsid = currentState.openAuthAssocTargetSsid
        val trimmedTarget = targetSsid.trim()
        val passphrase = currentState.wpa2Passphrase
        val routerIp = currentState.wpa2RouterIp
        val trimmedRouterIp = routerIp.trim()
        val clientIp = currentState.wpa2ClientIp
        val trimmedClientIp = clientIp.trim()
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isRunningDhcpDiscover ||
            currentState.isRunningWpa2Complete ||
            currentState.isRunningWpa2Handshake ||
            currentState.isRunningOpenAuthAssoc ||
            currentState.isRunningActiveScan ||
            currentState.isRunningPassiveScan ||
            currentState.isRunningRxdcCal ||
            currentState.isCalibrating ||
            currentState.isInitializingRf ||
            currentState.isInitializingBbp ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading ||
            currentState.runAllState.isRunning
        ) {
            appendLog(LogLevel.WARN, "Another USB operation is already running.")
            return
        }

        if (passphrase.isEmpty()) {
            val msg = "Enter WPA2 passphrase first (held in memory only)."
            _uiState.update { it.copy(wpa2CompleteStatusNote = msg) }
            appendLog(LogLevel.WARN, "Step 15c blocked: passphrase empty", msg)
            return
        }

        if (Mt7601uWpa2CompleteFrames.parseIpv4Address(trimmedRouterIp) == null) {
            val msg = "Enter a valid router IPv4 address (e.g. 192.168.1.1)."
            _uiState.update { it.copy(wpa2CompleteStatusNote = msg) }
            appendLog(LogLevel.WARN, "Step 15c blocked: invalid router IP \"$trimmedRouterIp\"", msg)
            return
        }

        val parsedClientIp = Mt7601uWpa2CompleteFrames.parseIpv4Address(trimmedClientIp)
        if (parsedClientIp == null || Mt7601uWpa2CompleteFrames.isAllZeroIpv4(parsedClientIp)) {
            val msg = "Enter a valid non-zero unused client IPv4 address (e.g. 192.168.1.250)."
            _uiState.update { it.copy(wpa2CompleteStatusNote = msg) }
            appendLog(LogLevel.WARN, "Step 15c blocked: invalid client IP \"$trimmedClientIp\"", msg)
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Please run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 15c blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(wpa2CompleteStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            appendBothDirect(
                LogLevel.ERROR,
                "=== STEP 15c SUMMARY: FAIL ===",
                "Target=$trimmedTarget | ARP=$trimmedClientIp -> $trimmedRouterIp\nM4=no | PTK=no | GTK=no | ARP=not proven\nMAC_SYS_CTRL=N/A | Firmware not running\nError: COM_REG0_NOT_1",
            )
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Steps 3-11 before Step 15c.",
            )
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 15c...")
            requestDevicePermission(device) {
                runWpa2Complete()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isRunningWpa2Complete = true,
                wpa2CompleteRestoreFailed = false,
                wpa2CompleteStatusNote = "Running Step 15c WPA2 Connect + ARP ($trimmedClientIp -> $trimmedRouterIp) on \"$trimmedTarget\"...",
                phase = SwitchPhase.RunningWpa2Complete(summary),
            )
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 15c: WPA2 Full Connect + ARP ($trimmedClientIp -> $trimmedRouterIp) -> \"$trimmedTarget\" (passphrase len=${passphrase.length})",
            null,
        )

        val eepromBytes = currentState.mt7601uEepromResult?.rawBytes
        viewModelScope.launch {
            try {
                when (
                    val outcome = Mt7601uWpa2Connector.runWpa2Complete(
                        manager = manager,
                        device = device,
                        eepromBytes = eepromBytes,
                        targetSsid = targetSsid,
                        passphrase = passphrase,
                        routerIp = trimmedRouterIp,
                        clientIp = trimmedClientIp,
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                        onMacRestoreCriticalError = { critMsg ->
                            _uiState.update { st ->
                                st.copy(
                                    wpa2CompleteRestoreFailed = true,
                                    wpa2CompleteStatusNote = critMsg,
                                )
                            }
                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                        },
                    )
                ) {
                    is Mt7601uWpa2Connector.Wpa2CompleteOutcome.Completed -> {
                        val result = outcome.result
                        _uiState.update {
                            it.copy(
                                isRunningWpa2Complete = false,
                                wpa2CompleteRestoreFailed = false,
                                mt7601uWpa2CompleteResult = result,
                                wpa2CompleteStatusNote = "${result.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)} · ${result.elapsedMs}ms",
                                phase = SwitchPhase.Wpa2CompleteCompleted(summary, result),
                            )
                        }
                    }

                    is Mt7601uWpa2Connector.Wpa2CompleteOutcome.FirmwareNotRunning -> {
                        val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                        _uiState.update {
                            it.copy(
                                isRunningWpa2Complete = false,
                                wpa2CompleteStatusNote = msg,
                                firmwareState = it.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = outcome.comReg0Value,
                                ),
                            )
                        }
                        failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                    }

                    is Mt7601uWpa2Connector.Wpa2CompleteOutcome.FailFastError -> {
                        val critMsg = if (outcome.restoreFailed) {
                            val macStr = outcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${outcome.detail}"
                        } else {
                            "${outcome.stage}: ${outcome.detail}"
                        }
                        _uiState.update {
                            it.copy(
                                isRunningWpa2Complete = false,
                                wpa2CompleteRestoreFailed = outcome.restoreFailed,
                                mt7601uWpa2CompleteResult = outcome.partialResult ?: it.mt7601uWpa2CompleteResult,
                                wpa2CompleteStatusNote = critMsg,
                            )
                        }
                        failSwitch(
                            message = if (outcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else outcome.message,
                            detail = critMsg,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                _uiState.update {
                    it.copy(
                        isRunningWpa2Complete = false,
                        wpa2CompleteStatusNote = "Step 15c cancelled (MAC_SYS_CTRL restored to 0x00000000).",
                    )
                }
                throw ce
            }
        }
    }

    fun runDhcpDiscover() {
        val currentState = _uiState.value
        val targetSsid = currentState.openAuthAssocTargetSsid
        val trimmedTarget = targetSsid.trim()
        val passphrase = currentState.wpa2Passphrase
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isRunningDhcpDiscover ||
            currentState.isRunningWpa2Complete ||
            currentState.isRunningWpa2Handshake ||
            currentState.isRunningOpenAuthAssoc ||
            currentState.isRunningActiveScan ||
            currentState.isRunningPassiveScan ||
            currentState.isRunningRxdcCal ||
            currentState.isCalibrating ||
            currentState.isInitializingRf ||
            currentState.isInitializingBbp ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading ||
            currentState.runAllState.isRunning
        ) {
            appendLog(LogLevel.WARN, "Another USB operation is already running.")
            return
        }

        if (passphrase.isEmpty()) {
            val msg = "Enter WPA2 passphrase first (held in memory only)."
            _uiState.update { it.copy(dhcpStatusNote = msg) }
            appendLog(LogLevel.WARN, "Step 16a blocked: passphrase empty", msg)
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Please run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 16a blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(dhcpStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            appendBothDirect(
                LogLevel.ERROR,
                "=== STEP 16a SUMMARY: FAIL ===",
                "AP=\"$trimmedTarget\" | M4=no | Outcome=no Offer\nDiscoverSent=0/${Mt7601uDhcpClient.MAX_DISCOVER_TRIES} | KeysWiped=false\nRX total=0 data=0 prot=0 DECRYPT=0 ICVERR=0 MICERR=0 | MAC_SYS_CTRL=N/A | Firmware not running\nError: COM_REG0_NOT_1",
            )
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Steps 3-11 before Step 16a.",
            )
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 16a...")
            requestDevicePermission(device) {
                runDhcpDiscover()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isRunningDhcpDiscover = true,
                dhcpRestoreFailed = false,
                dhcpStatusNote = "Running Step 16a DHCP Discover / Offer on \"$trimmedTarget\"...",
                phase = SwitchPhase.RunningDhcpDiscover(summary),
            )
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 16a: DHCP DISCOVER / OFFER only (no REQUEST) -> \"$trimmedTarget\" (passphrase len=${passphrase.length})",
            null,
        )

        val eepromBytes = currentState.mt7601uEepromResult?.rawBytes
        viewModelScope.launch {
            try {
                when (
                    val outcome = Mt7601uDhcpClient.runDhcpDiscover(
                        manager = manager,
                        device = device,
                        eepromBytes = eepromBytes,
                        targetSsid = targetSsid,
                        passphrase = passphrase,
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                        onMacRestoreCriticalError = { critMsg ->
                            _uiState.update { st ->
                                st.copy(
                                    dhcpRestoreFailed = true,
                                    dhcpStatusNote = critMsg,
                                )
                            }
                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                        },
                    )
                ) {
                    is Mt7601uDhcpClient.DhcpDiscoverOutcome.Completed -> {
                        val result = outcome.result
                        _uiState.update {
                            it.copy(
                                isRunningDhcpDiscover = false,
                                dhcpRestoreFailed = false,
                                mt7601uDhcpResult = result,
                                dhcpStatusNote = "${result.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)} · ${result.elapsedMs}ms",
                                phase = SwitchPhase.DhcpDiscoverCompleted(summary, result),
                            )
                        }
                    }

                    is Mt7601uDhcpClient.DhcpDiscoverOutcome.FirmwareNotRunning -> {
                        val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                        _uiState.update {
                            it.copy(
                                isRunningDhcpDiscover = false,
                                dhcpStatusNote = msg,
                                firmwareState = it.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = outcome.comReg0Value,
                                ),
                            )
                        }
                        failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                    }

                    is Mt7601uDhcpClient.DhcpDiscoverOutcome.FailFastError -> {
                        val critMsg = if (outcome.restoreFailed) {
                            val macStr = outcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${outcome.detail}"
                        } else {
                            "${outcome.stage}: ${outcome.detail}"
                        }
                        _uiState.update {
                            it.copy(
                                isRunningDhcpDiscover = false,
                                dhcpRestoreFailed = outcome.restoreFailed,
                                mt7601uDhcpResult = outcome.partialResult ?: it.mt7601uDhcpResult,
                                dhcpStatusNote = critMsg,
                            )
                        }
                        failSwitch(
                            message = if (outcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else outcome.message,
                            detail = critMsg,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                _uiState.update {
                    it.copy(
                        isRunningDhcpDiscover = false,
                        dhcpStatusNote = "Step 16a cancelled (MAC_SYS_CTRL restored to 0x00000000).",
                    )
                }
                throw ce
            }
        }
    }

    fun runDhcpPing() {
        val currentState = _uiState.value
        val targetSsid = currentState.openAuthAssocTargetSsid
        val trimmedTarget = targetSsid.trim()
        val passphrase = currentState.wpa2Passphrase
        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            currentState.isRunningDhcpPing ||
            currentState.isRunningDhcpDiscover ||
            currentState.isRunningWpa2Complete ||
            currentState.isRunningWpa2Handshake ||
            currentState.isRunningOpenAuthAssoc ||
            currentState.isRunningActiveScan ||
            currentState.isRunningPassiveScan ||
            currentState.isRunningRxdcCal ||
            currentState.isCalibrating ||
            currentState.isInitializingRf ||
            currentState.isInitializingBbp ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading ||
            currentState.runAllState.isRunning
        ) {
            appendLog(LogLevel.WARN, "Another USB operation is already running.")
            return
        }

        if (passphrase.isEmpty()) {
            val msg = "Enter WPA2 passphrase first (held in memory only)."
            _uiState.update { it.copy(dhcpPingStatusNote = msg) }
            appendLog(LogLevel.WARN, "Step 16b+16c blocked: passphrase empty", msg)
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Please run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 16b+16c blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(dhcpPingStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            appendBothDirect(
                LogLevel.ERROR,
                "=== STEP 16b+16c SUMMARY: FAIL ===",
                "DHCP ACK=no | Router=N/A | RouterMAC=N/A\nRouterPing=0/0 | PublicPing=0/0 | TX=0/${Mt7601uDhcpPingClient.MAX_TOTAL_DATA_TX_FRAMES}\nRX total=0 data=0 prot=0 DECRYPT=0 ICVERR=0 MICERR=0 | Release=false | KeysWiped=false | MAC_SYS_CTRL=N/A\nError: COM_REG0_NOT_1",
            )
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Steps 3-11 before Step 16b+16c.",
            )
            return
        }

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission for 148F:7601 before Step 16b+16c...")
            requestDevicePermission(device) {
                runDhcpPing()
            }
            return
        }

        val summary = device.toSummary(true)
        _uiState.update {
            it.copy(
                isRunningDhcpPing = true,
                dhcpPingRestoreFailed = false,
                dhcpPingStatusNote = "Running Step 16b+16c DHCP Lease + Ping on \"$trimmedTarget\"...",
                phase = SwitchPhase.RunningDhcpPing(summary),
            )
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 16b+16c: DHCP Lease + Router ARP + ICMP Ping -> \"$trimmedTarget\" (passphrase len=${passphrase.length})",
            null,
        )

        val eepromBytes = currentState.mt7601uEepromResult?.rawBytes
        viewModelScope.launch {
            try {
                when (
                    val outcome = Mt7601uDhcpPingClient.runDhcpAndPing(
                        manager = manager,
                        device = device,
                        eepromBytes = eepromBytes,
                        targetSsid = targetSsid,
                        passphrase = passphrase,
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                        onMacRestoreCriticalError = { critMsg ->
                            _uiState.update { st ->
                                st.copy(
                                    dhcpPingRestoreFailed = true,
                                    dhcpPingStatusNote = critMsg,
                                )
                            }
                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                        },
                    )
                ) {
                    is Mt7601uDhcpPingClient.DhcpPingOutcome.Completed -> {
                        val result = outcome.result
                        _uiState.update {
                            it.copy(
                                isRunningDhcpPing = false,
                                dhcpPingRestoreFailed = false,
                                mt7601uDhcpPingResult = result,
                                dhcpPingStatusNote = "${result.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)} · ${result.elapsedMs}ms",
                                phase = SwitchPhase.DhcpPingCompleted(summary, result),
                            )
                        }
                    }

                    is Mt7601uDhcpPingClient.DhcpPingOutcome.FirmwareNotRunning -> {
                        val regHex = outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1). Run Step 3 first."
                        _uiState.update {
                            it.copy(
                                isRunningDhcpPing = false,
                                dhcpPingStatusNote = msg,
                                firmwareState = it.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = outcome.comReg0Value,
                                ),
                            )
                        }
                        failSwitch("Run Step 3 first (COM_REG0 != 1)", msg)
                    }

                    is Mt7601uDhcpPingClient.DhcpPingOutcome.FailFastError -> {
                        val critMsg = if (outcome.restoreFailed) {
                            val macStr = outcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${outcome.detail}"
                        } else {
                            "${outcome.stage}: ${outcome.detail}"
                        }
                        _uiState.update {
                            it.copy(
                                isRunningDhcpPing = false,
                                dhcpPingRestoreFailed = outcome.restoreFailed,
                                mt7601uDhcpPingResult = outcome.partialResult ?: it.mt7601uDhcpPingResult,
                                dhcpPingStatusNote = critMsg,
                            )
                        }
                        failSwitch(
                            message = if (outcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else outcome.message,
                            detail = critMsg,
                        )
                    }
                }
            } catch (ce: CancellationException) {
                _uiState.update {
                    it.copy(
                        isRunningDhcpPing = false,
                        dhcpPingStatusNote = "Step 16b+16c cancelled (MAC_SYS_CTRL restored to 0x00000000).",
                    )
                }
                throw ce
            }
        }
    }

    // ==================== STEP 17a: PERSISTENT SESSION (FOREGROUND SERVICE) ====================

    fun connectSession() {
        val currentState = _uiState.value
        val targetSsid = currentState.openAuthAssocTargetSsid
        val trimmedTarget = targetSsid.trim()
        val passphrase = currentState.wpa2Passphrase

        if (currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            Mt7601uSessionController.isActive() ||
            supervisorJob?.isActive == true ||
            awaitingUsbReplugResume ||
            currentState.isRunningDhcpPing ||
            currentState.isRunningDhcpDiscover ||
            currentState.isRunningWpa2Complete ||
            currentState.isRunningWpa2Handshake ||
            currentState.isRunningOpenAuthAssoc ||
            currentState.isRunningActiveScan ||
            currentState.isRunningPassiveScan ||
            currentState.isRunningRxdcCal ||
            currentState.isCalibrating ||
            currentState.isInitializingRf ||
            currentState.isInitializingBbp ||
            currentState.isCheckingBbpWcid ||
            currentState.isInitializingMac ||
            currentState.isTestingMcu ||
            currentState.isReadingEeprom ||
            currentState.firmwareState.isUploading ||
            currentState.runAllState.isRunning
        ) {
            appendLog(LogLevel.WARN, "Another USB operation or session is already active.")
            return
        }

        if (trimmedTarget.isEmpty()) {
            val msg = "Enter target SSID first."
            _uiState.update { it.copy(sessionStatusNote = msg) }
            appendLog(LogLevel.WARN, "Step 17a blocked: SSID empty", msg)
            return
        }

        val isKnownOpen = currentState.selectedNetworkIsSecured == false ||
            currentState.scannedNetworks.firstOrNull {
                (currentState.selectedNetworkBssid != null && it.bssid == currentState.selectedNetworkBssid) ||
                    it.ssid == trimmedTarget
            }?.isSecured == false
        if (!(isKnownOpen && passphrase.isEmpty()) && passphrase.length !in 8..63) {
            val msg = "Enter an 8..63 character WPA2 passphrase (or select an Open network)."
            _uiState.update { it.copy(sessionStatusNote = msg) }
            appendLog(LogLevel.WARN, "Step 17a blocked: passphrase length invalid", msg)
            return
        }

        if (currentState.firmwareState.lastComReg0Value != 1) {
            val msg = "Firmware is not running (COM_REG0 != 1). Run Step 3 (Upload firmware) first."
            appendLog(LogLevel.WARN, "Step 17a blocked: COM_REG0 != 1", msg)
            _uiState.update { it.copy(sessionStatusNote = msg) }
            failSwitch("Run Step 3 first", msg)
            return
        }

        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            return
        }

        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                "148F:7601 not connected",
                "Plug in or switch the dongle first, then run Step 3 before Connect.",
            )
            return
        }

        if (currentState.savePassphraseEncrypted) {
            PassphraseKeystore.saveEncrypted(appContext, passphrase)
        }

        viewModelScope.launch {
            val granted = ensureDevicePermission(manager, device, "148F:7601 (Step 17a)")
            if (!granted) {
                _uiState.update {
                    it.copy(sessionStatusNote = "USB permission required to start persistent session.")
                }
                return@launch
            }

            if (Mt7601uSessionController.isActive()) {
                appendLog(LogLevel.WARN, "Step 17a session already active.")
                return@launch
            }

            val summary = device.toSummary(true)
            _uiState.update {
                it.copy(
                    sessionRestoreFailed = false,
                    hasSavedEncryptedPassphrase = PassphraseKeystore.hasSavedPassphrase(appContext),
                    sessionStatusNote = "Starting Step 17a persistent session for \"$trimmedTarget\"...",
                    phase = SwitchPhase.SessionConnecting(summary),
                )
            }
            launchSupervisedSessionOnly(
                device = device,
                targetSsid = targetSsid,
                passphraseChars = passphrase.toCharArray(),
            )
        }
    }

    fun disconnectSession() {
        val hasSessionOrSupervisor = _uiState.value.sessionSnapshot.state != SessionConnectionState.IDLE ||
            Mt7601uSessionController.isActive() ||
            supervisorJob?.isActive == true ||
            awaitingUsbReplugResume
        if (!hasSessionOrSupervisor) {
            return
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 17a: Disconnect requested by user (${nowLogTimestamp()})",
            null,
        )
        Mt7601uSessionController.markManualStopOrUnplug()
        BackgroundPersistencePrefs.clearActiveSessionState(appContext)
        PassphraseKeystore.clearStickyRestorePassphrase(appContext)
        stopSupervisorOnUserRequest()
        Mt7601uSessionController.releaseSupervisorForeground(appContext, removeNotification = true)
        Mt7601uSessionController.requestDisconnect(
            context = appContext,
            reason = "User Disconnect",
            detached = false,
        )
    }

    fun setWpsEnabled(enabled: Boolean) {
        WpsPreferences.setWpsEnabled(appContext, enabled)
        _uiState.update { it.copy(wpsEnabled = enabled) }
    }

    fun setKeepRunningInBackground(enabled: Boolean) {
        BackgroundPersistencePrefs.setKeepRunningInBackground(appContext, enabled)
        _uiState.update { it.copy(keepRunningInBackground = enabled) }
        if (!enabled) {
            BackgroundPersistencePrefs.clearActiveSessionState(appContext)
            PassphraseKeystore.clearStickyRestorePassphrase(appContext)
        } else {
            val sSnap = Mt7601uSessionController.snapshot.value
            val activeSsid = sSnap.ssid ?: activeSupervisorProfile?.ssid
            if (sSnap.state != SessionConnectionState.IDLE && !activeSsid.isNullOrBlank()) {
                val vpnActive = Mt7601uVpnController.isActive() || (activeSupervisorProfile?.wantVpn == true)
                val profile = activeSupervisorProfile
                val isOpen = (profile?.passphraseLength() ?: 0) == 0
                BackgroundPersistencePrefs.saveActiveSessionState(
                    context = appContext,
                    ssid = activeSsid,
                    vpnWasActive = vpnActive,
                    isOpenNetwork = isOpen,
                )
                if (profile != null) {
                    val passCopy = profile.copyPassphrase()
                    if (passCopy.isNotEmpty()) {
                        PassphraseKeystore.saveStickyRestorePassphrase(appContext, activeSsid, passCopy)
                    } else {
                        PassphraseKeystore.clearStickyRestorePassphrase(appContext)
                    }
                    passCopy.fill('\u0000')
                }
            }
        }
        appendLog(
            LogLevel.INFO,
            "Settings: Keep running in background ${if (enabled) "ENABLED" else "DISABLED"}",
            if (enabled) {
                "Service uses START_STICKY, holds WakeLock/WifiLock only while connected, and survives Recents swipe."
            } else {
                "Service uses START_NOT_STICKY and clears sticky restore credentials."
            },
        )
    }

    fun setFloatingSignalBubbleEnabled(enabled: Boolean) {
        BackgroundPersistencePrefs.setFloatingBubbleEnabled(appContext, enabled)
        _uiState.update { it.copy(floatingSignalBubbleEnabled = enabled) }
        refreshFloatingBubbleLive()
        appendLog(
            LogLevel.INFO,
            "Settings: Floating signal bubble ${if (enabled) "ENABLED" else "DISABLED"}",
            null,
        )
    }

    fun setFloatingBubbleSizeDp(sizeDp: Int) {
        val clamped = FloatingBubblePolicy.clampSizeDp(sizeDp)
        BackgroundPersistencePrefs.setFloatingBubbleSizeDp(appContext, clamped)
        _uiState.update { it.copy(floatingBubbleSizeDp = clamped) }
        refreshFloatingBubbleLive()
    }

    fun setFloatingBubbleStyle(style: FloatingBubbleStyle) {
        BackgroundPersistencePrefs.setFloatingBubbleStyle(appContext, style)
        _uiState.update { it.copy(floatingBubbleStyle = style) }
        refreshFloatingBubbleLive()
        appendLog(
            LogLevel.INFO,
            "Settings: Floating signal bubble style set to ${style.label}",
            null,
        )
    }

    fun setFloatingBubbleVisibilityMode(mode: FloatingBubbleVisibilityMode) {
        BackgroundPersistencePrefs.setFloatingBubbleVisibilityMode(appContext, mode)
        _uiState.update { it.copy(floatingBubbleVisibilityMode = mode) }
        refreshFloatingBubbleLive()
        appendLog(
            LogLevel.INFO,
            "Settings: Floating signal bubble mode set to ${mode.label}",
            null,
        )
    }

    fun setFloatingBubbleShowSpeed(show: Boolean) {
        BackgroundPersistencePrefs.setFloatingBubbleShowSpeed(appContext, show)
        _uiState.update { it.copy(floatingBubbleShowSpeed = show) }
        refreshFloatingBubbleLive()
    }

    fun setFloatingBubbleSpeedMode(mode: FloatingBubbleSpeedMode) {
        BackgroundPersistencePrefs.setFloatingBubbleSpeedMode(appContext, mode)
        _uiState.update { it.copy(floatingBubbleSpeedMode = mode) }
        refreshFloatingBubbleLive()
    }

    private fun syncDongleMacState() {
        _uiState.update { it.copy(dongleMacState = DongleMacManager.state.value) }
    }

    private fun recordFactoryMacFromEeprom(result: Mt7601uEepromResult) {
        if (result.rawBytes.size >= Mt7601uEepromReader.MT_EE_MAC_ADDR + 6) {
            val rawMac = result.rawBytes.copyOfRange(
                Mt7601uEepromReader.MT_EE_MAC_ADDR,
                Mt7601uEepromReader.MT_EE_MAC_ADDR + 6,
            )
            DongleMacManager.recordFactoryMac(appContext, rawMac)
            syncDongleMacState()
        }
    }

    fun setChangeMacOnEveryConnect(enabled: Boolean) {
        DongleMacManager.setChangeOnEveryConnect(appContext, enabled)
        syncDongleMacState()
        appendBothDirect(
            LogLevel.INFO,
            "Dongle MAC: 'Change MAC on every connect' set to ${if (enabled) "ON" else "OFF"}",
            DongleMacManager.formatSummaryLine(),
        )
    }

    fun randomiseDongleMac() {
        val (prevMac, newMac) = DongleMacManager.randomiseNow(appContext)
        val connected = Mt7601uSessionController.isActive() || Mt7601uVpnController.isActive()
        if (connected) {
            val notice = "Saved new MAC ($newMac). It will apply on your next connect."
            DongleMacManager.setPendingApply(pending = true, notice = notice)
            syncDongleMacState()
            appendBothDirect(
                LogLevel.INFO,
                "Dongle MAC randomised (pending next connect): ${prevMac ?: "Factory"} -> $newMac",
                "Active session kept running. New MAC will be written to MT_MAC_ADDR_DW0/DW1 on next connect.",
            )
            return
        }

        val targetBytes = DongleMacManager.parseMacHex(newMac)
        applyMacToIdleChipIfAttached(
            targetBytes = targetBytes,
            label = "Randomised",
            newMacDisplay = newMac,
            previousDisplay = prevMac ?: "Factory",
            extraNote = null,
        )
    }

    fun restoreOriginalDongleMac() {
        val (prevCustom, factoryMac) = DongleMacManager.restoreOriginal(appContext)
        val autoRotateNote = if (DongleMacManager.isChangeOnEveryConnectEnabled()) {
            " Note: 'Change MAC on every connect' is still ON."
        } else {
            ""
        }
        val targetDisplay = factoryMac ?: "Factory EEPROM MAC"
        val connected = Mt7601uSessionController.isActive() || Mt7601uVpnController.isActive()
        if (connected) {
            val notice = "Restored original MAC ($targetDisplay). It will apply on your next connect.$autoRotateNote"
            DongleMacManager.setPendingApply(pending = true, notice = notice)
            syncDongleMacState()
            appendBothDirect(
                LogLevel.INFO,
                "Dongle MAC restored to original (pending next connect): ${prevCustom ?: "N/A"} -> $targetDisplay",
                "Active session kept running.$autoRotateNote",
            )
            return
        }

        val targetBytes = factoryMac?.let(DongleMacManager::parseMacHex)
        applyMacToIdleChipIfAttached(
            targetBytes = targetBytes,
            label = "Restored original",
            newMacDisplay = targetDisplay,
            previousDisplay = prevCustom ?: "Factory",
            extraNote = autoRotateNote.takeIf { it.isNotBlank() },
        )
    }

    private fun applyMacToIdleChipIfAttached(
        targetBytes: ByteArray?,
        label: String,
        newMacDisplay: String,
        previousDisplay: String,
        extraNote: String?,
    ) {
        val manager = usbManager
        val device = findTargetWifiUsbDevice()
        if (manager == null || device == null || !manager.hasPermission(device) || targetBytes == null) {
            val notice = "Saved $label MAC ($newMacDisplay). Will be written to the dongle chip on next connect.${extraNote.orEmpty()}"
            DongleMacManager.setPendingApply(pending = true, notice = notice)
            syncDongleMacState()
            appendBothDirect(
                LogLevel.INFO,
                "Dongle MAC $label: $previousDisplay -> $newMacDisplay (pending chip write on next connect)",
                DongleMacManager.PHONE_MAC_UNCHANGED_NOTE,
            )
            return
        }

        DongleMacManager.setApplyingToChip(true, "Writing MAC $newMacDisplay to MT7601U registers...")
        syncDongleMacState()
        viewModelScope.launch(Dispatchers.IO) {
            val res = DongleMacManager.writeAndVerifyChipMac(manager, device, targetBytes)
            when (res) {
                is MacRegisterApplyResult.Verified -> {
                    val notice = "Applied $label MAC ($newMacDisplay) to MT7601U registers (verified).${extraNote.orEmpty()}"
                    DongleMacManager.setApplyingToChip(false, notice)
                    DongleMacManager.clearPendingFlag()
                    syncDongleMacState()
                    appendBothDirect(
                        LogLevel.SUCCESS,
                        "Dongle MAC $label: $previousDisplay -> $newMacDisplay (MT_MAC_ADDR_DW0=0x%08X, DW1=0x%08X verified)".format(
                            res.dw0,
                            res.dw1,
                        ),
                        DongleMacManager.PHONE_MAC_UNCHANGED_NOTE,
                    )
                }

                is MacRegisterApplyResult.Mismatch -> {
                    val notice = "Saved $label MAC ($newMacDisplay), chip read-back differed; it will be retried on next connect.${extraNote.orEmpty()}"
                    DongleMacManager.setApplyingToChip(false, notice)
                    DongleMacManager.setPendingApply(true, notice)
                    syncDongleMacState()
                    appendBothDirect(
                        LogLevel.WARN,
                        "Dongle MAC $label: $previousDisplay -> $newMacDisplay (register read-back mismatch)",
                        "DW0 exp=0x%08X got=0x%08X | DW1 exp=0x%08X got=0x%08X".format(
                            res.expectedDw0,
                            res.readDw0,
                            res.expectedDw1,
                            res.readDw1,
                        ),
                    )
                }

                is MacRegisterApplyResult.Failed -> {
                    val notice = "Saved $label MAC ($newMacDisplay). Will be written to chip on next connect.${extraNote.orEmpty()}"
                    DongleMacManager.setApplyingToChip(false, notice)
                    DongleMacManager.setPendingApply(true, notice)
                    syncDongleMacState()
                    appendBothDirect(
                        LogLevel.WARN,
                        "Dongle MAC $label: $previousDisplay -> $newMacDisplay (deferred to next connect: ${res.reason})",
                        DongleMacManager.PHONE_MAC_UNCHANGED_NOTE,
                    )
                }
            }
        }
    }

    fun setFloatingBubbleSpeedTextSize(size: FloatingBubbleSpeedTextSize) {
        BackgroundPersistencePrefs.setFloatingBubbleSpeedTextSize(appContext, size)
        _uiState.update { it.copy(floatingBubbleSpeedTextSize = size) }
        refreshFloatingBubbleLive()
    }

    private fun refreshFloatingBubbleLive() {
        val sSnap = Mt7601uSessionController.snapshot.value
        val vSnap = Mt7601uVpnController.snapshot.value
        FloatingSignalBubbleHost.updateFromPrefs(
            context = appContext,
            sessionState = sSnap.state,
            vpnState = vSnap.state,
            rssiDbm = sSnap.apRssiDbm,
        )
    }

    fun refreshVpnAppRouting() {
        viewModelScope.launch(Dispatchers.IO) {
            val routingState = VpnAppRoutingStore.loadUiState(appContext, Mt7601uVpnController.isActive())
            _uiState.update { it.copy(vpnAppRouting = routingState) }
        }
    }

    fun setVpnRoutingMode(mode: VpnAppRoutingMode) {
        VpnAppRoutingStore.setMode(appContext, mode)
        refreshVpnAppRouting()
    }

    fun setAppRoutedThroughDongle(packageName: String, routeThroughDongle: Boolean) {
        VpnAppRoutingStore.setAppRoutedThroughDongle(appContext, packageName, routeThroughDongle)
        refreshVpnAppRouting()
    }

    fun resetVpnAppRouting() {
        VpnAppRoutingStore.resetRoutingDefaults(appContext)
        refreshVpnAppRouting()
    }

    fun reconnectToApplyVpnRouting() {
        val sessionReady = Mt7601uSessionController.isDataPathReady()
        val vpnWasActive = Mt7601uVpnController.isActive() ||
            _uiState.value.vpnSnapshot.state != VpnBridgeState.IDLE
        if (!sessionReady) {
            if (vpnWasActive) {
                disconnectFullSequence()
            }
            return
        }
        viewModelScope.launch {
            val prevTransition = supervisorInReconnectOrTransition
            supervisorInReconnectOrTransition = true
            try {
                appendBothDirect(
                    LogLevel.STEP,
                    "Applying per-app VPN routing (restarting TUN interface)...",
                    null,
                )
                stopVpnForSupervisorAndAwaitIdle("Apply per-app VPN routing")
                delay(150L)
                Mt7601uVpnController.startVpn(
                    context = appContext,
                    config = Mt7601uVpnController.PendingVpnConfig(
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                    ),
                )
                refreshVpnAppRouting()
            } finally {
                supervisorInReconnectOrTransition = prevTransition
            }
        }
    }

    fun toggleAppBlocked(packageName: String, uid: Int, blocked: Boolean) {
        Mt7601uVpnController.toggleAppBlocked(
            context = appContext,
            packageName = packageName,
            uid = uid,
            blocked = blocked,
        )
    }

    fun unblockAllApps() {
        Mt7601uVpnController.unblockAllApps(appContext)
    }

    fun refreshAppsTraffic() {
        Mt7601uVpnController.refreshAppsSnapshot(appContext)
        refreshVpnAppRouting()
    }

    // ==================== STEP 17b: ANDROID VPNSERVICE RAW IPV4 BRIDGE ====================

    fun startVpn() {
        val currentState = _uiState.value
        if (Mt7601uVpnController.isActive() || currentState.vpnSnapshot.state != VpnBridgeState.IDLE) {
            appendLog(LogLevel.WARN, "Step 17b VPN is already active.")
            return
        }
        if (StandaloneVpnController.stopIfActiveForDongleVpn(appContext)) {
            appendLog(LogLevel.INFO, "Stopped standalone VPN Mode to start dongle VPN.")
        }
        val linkInfo = Mt7601uSessionController.currentVpnLinkInfo()
        if (currentState.sessionSnapshot.state != SessionConnectionState.CONNECTED ||
            linkInfo == null ||
            !Mt7601uSessionController.isDataPathReady()
        ) {
            val msg = "Connect Step 17a session first (waiting for CONNECTED state with DHCP lease)."
            _uiState.update { it.copy(vpnStatusNote = msg) }
            appendLog(LogLevel.WARN, "Step 17b blocked: Step 17a not connected", msg)
            return
        }

        activeSupervisorProfile?.wantVpn = true
        val keepInBg = BackgroundPersistencePrefs.isKeepRunningInBackground(appContext)
        if (keepInBg) {
            BackgroundPersistencePrefs.setActiveVpnFlag(appContext, true)
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 17b: Starting VPN raw IPv4 bridge (MTU=${Mt7601uVpnPackets.TUN_MTU}, ${if (keepInBg) "background persistent" else "10-min cap"})",
            null,
        )
        Mt7601uVpnController.startVpn(
            context = appContext,
            config = Mt7601uVpnController.PendingVpnConfig(
                log = ::appendCompactDirect,
                fullLog = ::appendFullOnly,
            ),
        )
    }

    fun stopVpn() {
        val hasVpnOrSupervisor = Mt7601uVpnController.isActive() ||
            _uiState.value.vpnSnapshot.state != VpnBridgeState.IDLE ||
            supervisorJob?.isActive == true ||
            awaitingUsbReplugResume
        if (!hasVpnOrSupervisor) {
            return
        }
        appendBothDirect(
            LogLevel.STEP,
            "Step 17b: Stop VPN requested by user (${nowLogTimestamp()})",
            null,
        )
        if (Mt7601uSessionController.isActive()) {
            BackgroundPersistencePrefs.setActiveVpnFlag(appContext, false)
        } else {
            BackgroundPersistencePrefs.clearActiveSessionState(appContext)
            PassphraseKeystore.clearStickyRestorePassphrase(appContext)
        }
        stopSupervisorOnUserRequest()
        Mt7601uSessionController.releaseSupervisorForeground(appContext, removeNotification = true)
        Mt7601uVpnController.stopVpn(appContext, "User Stop VPN")
    }

    private fun executeFirmwareUpload(
        manager: UsbManager,
        device: UsbDevice,
        fw: Mt7601uFirmwareImage,
        runMode: FirmwareRunMode = FirmwareRunMode.FULL_UPLOAD,
    ) {
        val summary = device.toSummary(true)
        val fwState = _uiState.value.firmwareState
        val maxChunkPayload = fwState.chunkPayloadBytes
            .coerceIn(4, Mt7601uProtocol.MCU_FW_URB_MAX_PAYLOAD) and 3.inv()
        val useUsbRequestUrb = fwState.useUsbRequestUrb
        val skipVendorReset = fwState.skipVendorReset

        _uiState.update {
            it.copy(
                phase = SwitchPhase.UploadingFirmware(summary),
                firmwareState = it.firmwareState.copy(
                    isUploading = true,
                    firmwareRunning = null,
                    lastComReg0Value = null,
                    statusNote = when (runMode) {
                        FirmwareRunMode.SPLIT_0X8000 -> "Running Split test at 0x8000..."
                        FirmwareRunMode.DIAG_0X8000 -> "Running 0x8000 @ 4KB USB diagnostic..."
                        FirmwareRunMode.FULL_UPLOAD -> "Uploading firmware to MT7601U..."
                    },
                ),
            )
        }

        if (runMode == FirmwareRunMode.FULL_UPLOAD) {
            viewModelScope.launch {
                when (
                    val outcome = FirmwareLoaderKnownGood.loadFirmware(
                        manager = manager,
                        device = device,
                        fw = fw,
                        chunkPayloadBytes = maxChunkPayload,
                        skipVendorReset = skipVendorReset,
                        useUsbRequestUrb = useUsbRequestUrb,
                        log = ::appendLog,
                    )
                ) {
                    is FirmwareLoaderKnownGood.FirmwareLoadOutcome.Completed -> {
                        val running = outcome.running
                        val lastReg0 = outcome.comReg0Value
                        _uiState.update {
                            it.copy(
                                firmwareState = it.firmwareState.copy(
                                    isUploading = false,
                                    firmwareRunning = running,
                                    lastComReg0Value = lastReg0,
                                    statusNote = if (running) {
                                        "Firmware running (COM_REG0=0x00000001)"
                                    } else {
                                        "COM_REG0=${lastReg0?.let { v -> Mt7601uProtocol.formatU32Hex(v) } ?: "N/A"} (not running)"
                                    },
                                ),
                                phase = SwitchPhase.FirmwareLoaded(
                                    device = summary,
                                    running = running,
                                    comReg0Value = lastReg0,
                                ),
                            )
                        }
                        val reg0Hex = lastReg0?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        appendStepSummary(
                            step = 3,
                            passed = running,
                            keyLine2 = "COM_REG0=$reg0Hex | fw_ver=0x%04X | build=0x%04X".format(fw.fwVer, fw.buildVer),
                            keyLine3 = "ILM=${fw.ilmBody.size}B + DLM=${fw.dlmBody.size}B + IVB=${fw.ivb.size}B",
                            statusLine4 = "chunk=${maxChunkPayload}B skip_reset=$skipVendorReset urb=$useUsbRequestUrb",
                            errorCode = if (running) "NONE" else "COM_REG0_TIMEOUT ($reg0Hex)",
                        )
                    }
                    is FirmwareLoaderKnownGood.FirmwareLoadOutcome.Failed -> {
                        failFirmwareUpload(outcome.message, outcome.detail)
                    }
                }
            }
            return
        }

        appendLog(
            LogLevel.STEP,
            when (runMode) {
                FirmwareRunMode.SPLIT_0X8000 -> "Step 3 (SPLIT TEST 0x8000): Running Split test at 0x8000 (no IVB)..."
                FirmwareRunMode.DIAG_0X8000 -> "Step 3 (DIAGNOSTIC UNSURE): Testing 0x8000 boundary at 4KB USB..."
                FirmwareRunMode.FULL_UPLOAD -> "Step 3: Uploading firmware to MT7601U..."
            },
            "transport=${if (useUsbRequestUrb) "UsbRequest URB (UNSURE)" else "bulkTransfer (sync)"} | vendor_reset=${if (skipVendorReset) "SKIP (UNSURE)" else "ON (mcu.c)"}",
        )

        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                var connection: UsbDeviceConnection? = null
                var claimedInterface: UsbInterface? = null

                try {
                    if (device.interfaceCount == 0) {
                        failFirmwareUpload("148F:7601 reports 0 USB interfaces", null)
                        return@withContext
                    }

                    val intf0 = device.getInterface(0)
                    val epOutInband = findInbandOutEndpoint(intf0)
                    if (epOutInband == null) {
                        failFirmwareUpload("No bulk OUT endpoint found on interface 0", null)
                        return@withContext
                    }

                    appendLog(
                        LogLevel.STEP,
                        "Step 3.1: Opening 148F:7601 & claiming interface 0 (force=true)...",
                        "MT_EP_OUT_INBAND_CMD (first bulk OUT) = 0x%02X (maxPacket=${epOutInband.maxPacketSize}B)".format(
                            epOutInband.address,
                        ),
                    )
                    connection = manager.openDevice(device)
                    if (connection == null) {
                        failFirmwareUpload("openDevice() returned null", null)
                        return@withContext
                    }
                    val claimed = connection.claimInterface(intf0, true)
                    appendLog(LogLevel.INFO, "claimInterface(0, force=true) -> $claimed")
                    if (!claimed) {
                        failFirmwareUpload("claimInterface(0, force=true) returned false", null)
                        return@withContext
                    }
                    claimedInterface = intf0

                    // Following init.c: mt7601u_init_hardware() -> mt7601u_chip_onoff(dev, true, false) -> mt7601u_wait_asic_ready()
                    appendLog(
                        LogLevel.STEP,
                        "Step 3.2: Hardware power-on (init.c: mt7601u_chip_onoff(true, false) & wait_asic_ready)",
                    )

                    val macPre = readMt7601uRegister(connection, "MT_MAC_CSR0", Mt7601uProtocol.MT_MAC_CSR0)
                    if (macPre.decodedValue == null || macPre.decodedValue == 0 || macPre.decodedValue == -1) {
                        failFirmwareUpload("MT_MAC_CSR0 not ready (${macPre.valueHex()})", macPre.error)
                        return@withContext
                    }

                    // mt7601u_chip_onoff(dev, true, false):
                    // val = mt7601u_rr(dev, MT_WLAN_FUN_CTRL); mt7601u_wr(dev, MT_WLAN_FUN_CTRL, val); udelay(20);
                    val funCtrlRead = readMt7601uRegister(connection, "MT_WLAN_FUN_CTRL", Mt7601uProtocol.MT_WLAN_FUN_CTRL)
                    val funCtrlInitial = funCtrlRead.decodedValue
                    if (funCtrlInitial == null) {
                        failFirmwareUpload("Failed reading MT_WLAN_FUN_CTRL (0x0080)", funCtrlRead.error)
                        return@withContext
                    }
                    if (!writeMt7601uReg32(connection, "MT_WLAN_FUN_CTRL", Mt7601uProtocol.MT_WLAN_FUN_CTRL, funCtrlInitial)) {
                        failFirmwareUpload("Failed writing MT_WLAN_FUN_CTRL (0x0080)", null)
                        return@withContext
                    }
                    delay(1)

                    // mt7601u_set_wlan_state(dev, val, true): enable WLAN_EN | WLAN_CLK_EN
                    val funCtrlEnabled = funCtrlInitial or
                        Mt7601uProtocol.MT_WLAN_FUN_CTRL_WLAN_EN or
                        Mt7601uProtocol.MT_WLAN_FUN_CTRL_WLAN_CLK_EN
                    if (!writeMt7601uReg32(connection, "MT_WLAN_FUN_CTRL (+WLAN_EN|CLK_EN)", Mt7601uProtocol.MT_WLAN_FUN_CTRL, funCtrlEnabled)) {
                        failFirmwareUpload("Failed enabling WLAN clock/power in MT_WLAN_FUN_CTRL", null)
                        return@withContext
                    }
                    delay(1)

                    var xtalPllReady = false
                    for (attempt in 1..200) {
                        val cmb = readMt7601uRegister(
                            connection,
                            "MT_CMB_CTRL (poll #$attempt)",
                            Mt7601uProtocol.MT_CMB_CTRL,
                            logSuccess = attempt == 1,
                        )
                        val v = cmb.decodedValue
                        if (v != null &&
                            (v and Mt7601uProtocol.MT_CMB_CTRL_XTAL_RDY) != 0 &&
                            (v and Mt7601uProtocol.MT_CMB_CTRL_PLL_LD) != 0
                        ) {
                            appendLog(
                                LogLevel.INFO,
                                "MT_CMB_CTRL (0x0020) = ${cmb.valueHex()} -> XTAL_RDY & PLL_LD ready (poll #$attempt)",
                            )
                            xtalPllReady = true
                            break
                        }
                        delay(1)
                    }
                    if (!xtalPllReady) {
                        appendLog(LogLevel.WARN, "PLL and XTAL check did not report ready within 200 polls (continuing per init.c)")
                    }

                    // Following mcu.c: mt7601u_load_firmware() verbatim
                    appendLog(
                        LogLevel.STEP,
                        "Step 3.3: Executing mt7601u_load_firmware() register sequence (mcu.c)",
                    )

                    val dmaBulkBits = Mt7601uProtocol.MT_USB_DMA_CFG_RX_BULK_EN or
                        Mt7601uProtocol.MT_USB_DMA_CFG_TX_BULK_EN

                    // Line 316: mt7601u_wr(dev, MT_USB_DMA_CFG, (RX_BULK_EN | TX_BULK_EN));
                    if (!writeMt7601uReg32(connection, "MT_USB_DMA_CFG", Mt7601uProtocol.MT_USB_DMA_CFG, dmaBulkBits)) {
                        failFirmwareUpload("Failed writing MT_USB_DMA_CFG", null)
                        return@withContext
                    }

                    // Line 319: if (firmware_running(dev)) return ...
                    val preCheck = readMt7601uRegister(
                        connection = connection,
                        registerName = "MT_MCU_COM_REG0 (firmware_running)",
                        offset = Mt7601uProtocol.MT_MCU_COM_REG0,
                    )
                    if (preCheck.decodedValue == 1) {
                        appendLog(
                            LogLevel.SUCCESS,
                            "Chip reports firmware already running (MT_MCU_COM_REG0 == 0x00000001)!",
                            "Skipping reset & upload per mt7601u_load_firmware().",
                        )
                        _uiState.update {
                            it.copy(
                                firmwareState = it.firmwareState.copy(
                                    isUploading = false,
                                    firmwareRunning = true,
                                    lastComReg0Value = 1,
                                    statusNote = "Firmware already running (COM_REG0=0x00000001)",
                                ),
                                phase = SwitchPhase.FirmwareLoaded(summary, running = true, comReg0Value = 1),
                            )
                        }
                        return@withContext
                    }

                    // Line 358: mt7601u_wr(dev, 0x94c, 0);
                    if (!writeMt7601uReg32(connection, "REG_0x094C (literal in mcu.c)", Mt7601uProtocol.MT_MCU_INIT_REG_094C, 0)) {
                        failFirmwareUpload("Failed writing 0x094C = 0x00000000", null)
                        return@withContext
                    }
                    // Line 359: mt7601u_wr(dev, MT_FCE_PSE_CTRL, 0);
                    if (!writeMt7601uReg32(connection, "MT_FCE_PSE_CTRL", Mt7601uProtocol.MT_FCE_PSE_CTRL, 0)) {
                        failFirmwareUpload("Failed writing MT_FCE_PSE_CTRL (0x0800) = 0", null)
                        return@withContext
                    }

                    // Line 361-362: mt7601u_vendor_reset(dev); msleep(5);
                    if (skipVendorReset) {
                        appendLog(
                            LogLevel.WARN,
                            "Step 3.3 [UNSURE]: Skipping MT_VEND_DEV_MODE_RESET (0x0001) per toggle",
                            "Testing known Linux mt7601u quirk where vendor_reset may wedge newer silicon.",
                        )
                    } else {
                        val resetRet = controlTransferOutWithRetry(
                            connection = connection,
                            label = "MT_VEND_DEV_MODE_RESET",
                            req = Mt7601uProtocol.MT_VEND_DEV_MODE,
                            wValue = Mt7601uProtocol.MT_VEND_DEV_MODE_RESET,
                            wIndex = 0x0000,
                            data = null,
                        )
                        if (resetRet < 0) {
                            failFirmwareUpload("mt7601u_vendor_reset failed (ret=$resetRet)", null)
                            return@withContext
                        }
                        delay(5)
                    }

                    // Line 364-367:
                    // mt7601u_wr(dev, 0xa44, 0);
                    // mt7601u_wr(dev, 0x230, 0x84210);
                    // mt7601u_wr(dev, 0x400, 0x80c00);
                    // mt7601u_wr(dev, 0x800, 1);
                    if (!writeMt7601uReg32(connection, "REG_0x0A44 (literal in mcu.c)", Mt7601uProtocol.MT_MCU_INIT_REG_0A44, 0)) {
                        failFirmwareUpload("Failed writing 0x0A44 = 0x00000000", null)
                        return@withContext
                    }
                    if (!writeMt7601uReg32(connection, "MT_FCE_DMA_ADDR (0x0230 literal in mcu.c)", Mt7601uProtocol.MT_FCE_DMA_ADDR, Mt7601uProtocol.MT_FCE_DMA_ADDR_INIT_VAL)) {
                        failFirmwareUpload("Failed writing MT_FCE_DMA_ADDR (0x0230) = 0x00084210", null)
                        return@withContext
                    }
                    if (!writeMt7601uReg32(connection, "MT_PBF_SYS_CTRL (0x0400 literal in mcu.c)", Mt7601uProtocol.MT_PBF_SYS_CTRL, Mt7601uProtocol.MT_PBF_SYS_CTRL_INIT_VAL)) {
                        failFirmwareUpload("Failed writing MT_PBF_SYS_CTRL (0x0400) = 0x00080C00", null)
                        return@withContext
                    }
                    if (!writeMt7601uReg32(connection, "MT_FCE_PSE_CTRL (0x0800 literal in mcu.c)", Mt7601uProtocol.MT_FCE_PSE_CTRL, 1)) {
                        failFirmwareUpload("Failed writing MT_FCE_PSE_CTRL (0x0800) = 1", null)
                        return@withContext
                    }

                    // Line 369-372: mt7601u_rmw(dev, MT_PBF_CFG, 0, TX0Q_EN | TX1Q_EN | TX2Q_EN | TX3Q_EN);
                    val curPbfCfg = readMt7601uRegister(
                        connection,
                        "MT_PBF_CFG",
                        Mt7601uProtocol.MT_PBF_CFG,
                    )
                    if (curPbfCfg.decodedValue == null) {
                        failFirmwareUpload("Failed reading MT_PBF_CFG (0x0404)", curPbfCfg.error)
                        return@withContext
                    }
                    val nextPbfCfg = curPbfCfg.decodedValue or Mt7601uProtocol.MT_PBF_CFG_TXQ_EN_MASK
                    if (!writeMt7601uReg32(connection, "MT_PBF_CFG (+TX0Q..TX3Q)", Mt7601uProtocol.MT_PBF_CFG, nextPbfCfg)) {
                        failFirmwareUpload("Failed writing MT_PBF_CFG (0x0404)", null)
                        return@withContext
                    }

                    // Line 374: mt7601u_wr(dev, MT_FCE_PSE_CTRL, 1);
                    if (!writeMt7601uReg32(connection, "MT_FCE_PSE_CTRL", Mt7601uProtocol.MT_FCE_PSE_CTRL, 1)) {
                        failFirmwareUpload("Failed writing MT_FCE_PSE_CTRL (0x0800) = 1", null)
                        return@withContext
                    }

                    // Line 376-380: MT_USB_DMA_CFG + TX_CLR toggle
                    if (!writeMt7601uReg32(connection, "MT_USB_DMA_CFG", Mt7601uProtocol.MT_USB_DMA_CFG, dmaBulkBits)) {
                        failFirmwareUpload("Failed writing MT_USB_DMA_CFG (0x0238)", null)
                        return@withContext
                    }
                    val curDmaCfg = readMt7601uRegister(connection, "MT_USB_DMA_CFG", Mt7601uProtocol.MT_USB_DMA_CFG)
                    if (curDmaCfg.decodedValue == null) {
                        failFirmwareUpload("Failed reading MT_USB_DMA_CFG (0x0238)", curDmaCfg.error)
                        return@withContext
                    }
                    val withClr = curDmaCfg.decodedValue or Mt7601uProtocol.MT_USB_DMA_CFG_TX_CLR
                    if (!writeMt7601uReg32(connection, "MT_USB_DMA_CFG (+TX_CLR)", Mt7601uProtocol.MT_USB_DMA_CFG, withClr)) {
                        failFirmwareUpload("Failed setting MT_USB_DMA_CFG_TX_CLR", null)
                        return@withContext
                    }
                    val withoutClr = withClr and Mt7601uProtocol.MT_USB_DMA_CFG_TX_CLR.inv()
                    if (!writeMt7601uReg32(connection, "MT_USB_DMA_CFG (-TX_CLR)", Mt7601uProtocol.MT_USB_DMA_CFG, withoutClr)) {
                        failFirmwareUpload("Failed clearing MT_USB_DMA_CFG_TX_CLR", null)
                        return@withContext
                    }

                    // Line 382-389: FCE TX FS & PDMA setup
                    if (!writeMt7601uReg32(connection, "MT_TX_CPU_FROM_FCE_BASE_PTR", Mt7601uProtocol.MT_TX_CPU_FROM_FCE_BASE_PTR, Mt7601uProtocol.MT_TX_CPU_FROM_FCE_BASE_PTR_VAL)) {
                        failFirmwareUpload("Failed writing MT_TX_CPU_FROM_FCE_BASE_PTR (0x09A0)", null)
                        return@withContext
                    }
                    if (!writeMt7601uReg32(connection, "MT_TX_CPU_FROM_FCE_MAX_COUNT", Mt7601uProtocol.MT_TX_CPU_FROM_FCE_MAX_COUNT, Mt7601uProtocol.MT_TX_CPU_FROM_FCE_MAX_COUNT_VAL)) {
                        failFirmwareUpload("Failed writing MT_TX_CPU_FROM_FCE_MAX_COUNT (0x09A4)", null)
                        return@withContext
                    }
                    if (!writeMt7601uReg32(connection, "MT_FCE_PDMA_GLOBAL_CONF", Mt7601uProtocol.MT_FCE_PDMA_GLOBAL_CONF, Mt7601uProtocol.MT_FCE_PDMA_GLOBAL_CONF_VAL)) {
                        failFirmwareUpload("Failed writing MT_FCE_PDMA_GLOBAL_CONF (0x09C4)", null)
                        return@withContext
                    }
                    if (!writeMt7601uReg32(connection, "MT_FCE_SKIP_FS", Mt7601uProtocol.MT_FCE_SKIP_FS, Mt7601uProtocol.MT_FCE_SKIP_FS_VAL)) {
                        failFirmwareUpload("Failed writing MT_FCE_SKIP_FS (0x0A6C)", null)
                        return@withContext
                    }

                    // Pre-upload diagnostic read-only snapshot (verified regs from regs.h/mcu.h)
                    readMt7601uRegister(connection, "PRE_DMA MT_USB_DMA_CFG", Mt7601uProtocol.MT_USB_DMA_CFG)
                    readMt7601uRegister(connection, "PRE_DMA MT_PBF_SYS_CTRL", Mt7601uProtocol.MT_PBF_SYS_CTRL)
                    readMt7601uRegister(connection, "PRE_DMA MT_PBF_CFG", Mt7601uProtocol.MT_PBF_CFG)
                    readMt7601uRegister(connection, "PRE_DMA MT_FCE_PSE_CTRL", Mt7601uProtocol.MT_FCE_PSE_CTRL)
                    readMt7601uRegister(connection, "PRE_DMA MT_TX_CPU_FROM_FCE_BASE_PTR", Mt7601uProtocol.MT_TX_CPU_FROM_FCE_BASE_PTR)
                    readMt7601uRegister(connection, "PRE_DMA MT_TX_CPU_FROM_FCE_MAX_COUNT", Mt7601uProtocol.MT_TX_CPU_FROM_FCE_MAX_COUNT)
                    readMt7601uRegister(connection, "PRE_DMA MT_TX_CPU_FROM_FCE_CPU_DESC_IDX", Mt7601uProtocol.MT_TX_CPU_FROM_FCE_CPU_DESC_IDX)
                    readMt7601uRegister(connection, "PRE_DMA MT_FCE_PDMA_GLOBAL_CONF", Mt7601uProtocol.MT_FCE_PDMA_GLOBAL_CONF)
                    readMt7601uRegister(connection, "PRE_DMA MT_FCE_SKIP_FS", Mt7601uProtocol.MT_FCE_SKIP_FS)
                    readMt7601uRegister(connection, "PRE_DMA MT_MCU_COM_REG0", Mt7601uProtocol.MT_MCU_COM_REG0)
                    readMt7601uRegister(connection, "PRE_DMA MT_MCU_COM_REG1", Mt7601uProtocol.MT_MCU_COM_REG1)
                    readMt7601uRegister(connection, "PRE_DMA MT_FCE_DMA_ADDR", Mt7601uProtocol.MT_FCE_DMA_ADDR)
                    readMt7601uRegister(connection, "PRE_DMA MT_FCE_DMA_LEN", Mt7601uProtocol.MT_FCE_DMA_LEN)

                    if (runMode == FirmwareRunMode.SPLIT_0X8000) {
                        executeSplit0x8000Test(
                            connection = connection,
                            epOut = epOutInband,
                            fw = fw,
                            useUsbRequestUrb = useUsbRequestUrb,
                            summary = summary,
                        )
                        return@withContext
                    }

                    if (runMode == FirmwareRunMode.DIAG_0X8000) {
                        appendLog(
                            LogLevel.STEP,
                            "Step 3.4 [DIAGNOSTIC UNSURE]: 2-chunk 0x8000 boundary test (~4KB USB, no IVB)",
                            "Chunk #1: 2048 B -> dst=0x00000040 | Chunk #2: 2048 B -> dst=0x00007840 (crosses 0x8000 at ~4KB USB total)",
                        )
                        val diagLen1 = minOf(0x0800, fw.ilmBody.size)
                        val chunk1 = fw.ilmBody.copyOfRange(0, diagLen1)
                        val ok1 = sendSingleFirmwareChunk(
                            connection = connection,
                            epOut = epOutInband,
                            chunkLabel = "DIAG chunk #1",
                            chunk = chunk1,
                            dstAddr = Mt7601uProtocol.MT_MCU_IVB_SIZE,
                            useUsbRequestUrb = useUsbRequestUrb,
                            readPostSnapshot = true,
                        )
                        if (!ok1) return@withContext

                        val offset2 = 0x7800
                        if (fw.ilmBody.size <= offset2) {
                            failFirmwareUpload("ILM body too short (${fw.ilmBody.size} B) for 0x7800 offset test", null)
                            return@withContext
                        }
                        val diagLen2 = minOf(0x0800, fw.ilmBody.size - offset2)
                        val chunk2 = fw.ilmBody.copyOfRange(offset2, offset2 + diagLen2)
                        val ok2 = sendSingleFirmwareChunk(
                            connection = connection,
                            epOut = epOutInband,
                            chunkLabel = "DIAG chunk #2",
                            chunk = chunk2,
                            dstAddr = Mt7601uProtocol.MT_MCU_IVB_SIZE + offset2,
                            useUsbRequestUrb = useUsbRequestUrb,
                            readPostSnapshot = false,
                        )
                        if (ok2) {
                            appendLog(
                                LogLevel.SUCCESS,
                                "DIAGNOSIS PASS: dst=0x00007840..0x0000803F ACKed at ~4KB USB!",
                                "0x8000 ILM address works! Failure at ~32KB in full upload is due to cumulative USB/PSE buffer or bulk transport, NOT 0x8000 RAM boundary.",
                            )
                            _uiState.update {
                                it.copy(
                                    firmwareState = it.firmwareState.copy(
                                        isUploading = false,
                                        statusNote = "DIAG PASS: 0x7840..0x803F ACKed at 4KB USB",
                                    ),
                                    phase = SwitchPhase.SwitchedToWifi(summary),
                                )
                            }
                        } else {
                            appendLog(
                                LogLevel.ERROR,
                                "DIAGNOSIS FAIL: dst=0x00007840..0x0000803F failed even at ~4KB USB!",
                                "Confirms hardware/BootROM/vendor_reset rejects dst >= 0x8000 regardless of USB byte count.",
                            )
                        }
                        return@withContext
                    }

                    // Remaining path in this coroutine is diagnostic-only (FULL_UPLOAD already delegated to FirmwareLoaderKnownGood)
                } catch (e: Exception) {
                    failFirmwareUpload(
                        "Firmware diagnostic exception: ${e.message ?: e::class.java.simpleName}",
                        e.stackTraceToString().take(400),
                    )
                } finally {
                    if (connection != null && claimedInterface != null) {
                        val released = runCatching { connection.releaseInterface(claimedInterface) }.getOrNull()
                        appendLog(LogLevel.INFO, "releaseInterface(0) -> $released")
                    }
                    if (connection != null) {
                        runCatching { connection.close() }
                        appendLog(LogLevel.INFO, "UsbDeviceConnection closed")
                    }
                }
            }
        }
    }

    private suspend fun sendSingleFirmwareChunk(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        chunkLabel: String,
        chunk: ByteArray,
        dstAddr: Int,
        useUsbRequestUrb: Boolean,
        readPostSnapshot: Boolean,
    ): Boolean {
        val lenAligned = Mt7601uProtocol.roundUp4(chunk.size)
        val packet = Mt7601uProtocol.buildDmaFwChunkPacket(chunk)
        val txdWord = Mt7601uProtocol.decodeLe32(packet, 0)

        appendLog(
            LogLevel.STEP,
            "$chunkLabel: len=${chunk.size} B (aligned=$lenAligned B, pkt=${packet.size} B) -> dst=0x%08X, TXD=0x%08X".format(
                dstAddr,
                txdWord,
            ),
        )

        // 1) MT_FCE_DMA_ADDR = dstAddr via MT_VEND_WRITE_FCE (0x42)
        if (!writeMt7601uVendorSingle(
                connection = connection,
                req = Mt7601uProtocol.MT_VEND_WRITE_FCE,
                reqLabel = "MT_VEND_WRITE_FCE",
                regName = "MT_FCE_DMA_ADDR",
                offset = Mt7601uProtocol.MT_FCE_DMA_ADDR,
                value32 = dstAddr,
            )
        ) {
            failFirmwareUpload("$chunkLabel: failed writing MT_FCE_DMA_ADDR", null)
            return false
        }

        // 2) MT_FCE_DMA_LEN = (lenAligned << 16) via MT_VEND_WRITE_FCE (0x42)
        val dmaLenVal = lenAligned shl 16
        if (!writeMt7601uVendorSingle(
                connection = connection,
                req = Mt7601uProtocol.MT_VEND_WRITE_FCE,
                reqLabel = "MT_VEND_WRITE_FCE",
                regName = "MT_FCE_DMA_LEN",
                offset = Mt7601uProtocol.MT_FCE_DMA_LEN,
                value32 = dmaLenVal,
            )
        ) {
            failFirmwareUpload("$chunkLabel: failed writing MT_FCE_DMA_LEN", null)
            return false
        }

        // 3) Bulk OUT on MT_EP_OUT_INBAND_CMD (1000ms timeout per mcu.c)
        val bulkRet = sendBulkOutPacket(
            connection = connection,
            epOut = epOut,
            packet = packet,
            chunkLabel = chunkLabel,
            useUsbRequestUrb = useUsbRequestUrb,
        )
        if (bulkRet != packet.size) {
            failFirmwareUpload(
                "$chunkLabel bulk OUT failed (ret=$bulkRet, expected=${packet.size})",
                null,
            )
            return false
        }

        // 4) Increment MT_TX_CPU_FROM_FCE_CPU_DESC_IDX (0x09A8)
        val descRead = readMt7601uRegister(
            connection = connection,
            registerName = "MT_TX_CPU_FROM_FCE_CPU_DESC_IDX",
            offset = Mt7601uProtocol.MT_TX_CPU_FROM_FCE_CPU_DESC_IDX,
        )
        if (descRead.decodedValue == null) {
            failFirmwareUpload(
                "$chunkLabel: failed reading MT_TX_CPU_FROM_FCE_CPU_DESC_IDX",
                descRead.error,
            )
            return false
        }
        val nextIdx = descRead.decodedValue + 1
        if (!writeMt7601uReg32(
                connection = connection,
                regName = "MT_TX_CPU_FROM_FCE_CPU_DESC_IDX",
                offset = Mt7601uProtocol.MT_TX_CPU_FROM_FCE_CPU_DESC_IDX,
                value32 = nextIdx,
            )
        ) {
            failFirmwareUpload(
                "$chunkLabel: failed writing MT_TX_CPU_FROM_FCE_CPU_DESC_IDX",
                null,
            )
            return false
        }

        // 5) Poll MT_MCU_COM_REG1 (0x0734) for BIT(31) up to 500ms
        val deadlineMs = System.currentTimeMillis() + Mt7601uProtocol.MCU_POLL_TIMEOUT_MS
        var ready = false
        var reg1PollCount = 0
        while (true) {
            reg1PollCount++
            val reg1 = readMt7601uRegister(
                connection = connection,
                registerName = "MT_MCU_COM_REG1 (poll #$reg1PollCount)",
                offset = Mt7601uProtocol.MT_MCU_COM_REG1,
                logSuccess = reg1PollCount == 1,
            )
            val v = reg1.decodedValue
            if (v != null && (v and Mt7601uProtocol.MT_MCU_COM_REG1_FW_READY_BIT) != 0) {
                appendLog(
                    LogLevel.RX,
                    "MT_MCU_COM_REG1 (0x0734) = ${reg1.valueHex()} -> BIT(31) ACK (poll #$reg1PollCount)",
                )
                ready = true
                break
            }
            if (System.currentTimeMillis() >= deadlineMs) break
            delay(10)
        }
        if (!ready) {
            failFirmwareUpload(
                "$chunkLabel: timed out waiting for MT_MCU_COM_REG1 BIT(31)",
                "MCU did not acknowledge chunk within ${Mt7601uProtocol.MCU_POLL_TIMEOUT_MS}ms.",
            )
            return false
        }

        if (readPostSnapshot) {
            readMt7601uRegister(
                connection = connection,
                registerName = "POST_CHUNK1 MT_FCE_DMA_LEN",
                offset = Mt7601uProtocol.MT_FCE_DMA_LEN,
            )
            readMt7601uRegister(
                connection = connection,
                registerName = "POST_CHUNK1 MT_USB_DMA_CFG",
                offset = Mt7601uProtocol.MT_USB_DMA_CFG,
            )
            readMt7601uRegister(
                connection = connection,
                registerName = "POST_CHUNK1 MT_FCE_PSE_CTRL",
                offset = Mt7601uProtocol.MT_FCE_PSE_CTRL,
            )
        }

        return true
    }

    private suspend fun executeSplit0x8000Test(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        fw: Mt7601uFirmwareImage,
        useUsbRequestUrb: Boolean,
        summary: UsbDeviceSummary,
    ) {
        val requiredSize = 0x7FC0 + 2048
        if (fw.ilmBody.size < requiredSize) {
            failFirmwareUpload("ILM body too short (${fw.ilmBody.size} B < $requiredSize B) for Split test at 0x8000", null)
            appendLog(LogLevel.ERROR, "Split test result: A skipped / B skipped / C skipped")
            return
        }

        appendLog(
            LogLevel.STEP,
            "Step 3.4 [SPLIT TEST 0x8000]: A(2048B @ 0x0040) -> B(1984B @ 0x7840..0x8000) -> C(2048B @ 0x8000), no IVB",
            "30ms delay after each bulk OUT and after each ACK | stop on first failed read (max 2 tries, 50ms gap)",
        )

        var statusA = "A skipped"
        var statusB = "B skipped"
        var statusC = "C skipped"
        var allOk = false

        try {
            val chunkA = fw.ilmBody.copyOfRange(0, 2048)
            val okA = sendSplitTestChunk(
                connection = connection,
                epOut = epOut,
                shortKey = "A",
                chunkLabel = "Split Chunk A",
                chunk = chunkA,
                dstAddr = 0x00000040,
                useUsbRequestUrb = useUsbRequestUrb,
            )
            statusA = if (okA) "A ok" else "A FAIL"
            if (!okA) return

            val chunkB = fw.ilmBody.copyOfRange(0x7800, 0x7800 + 1984)
            val okB = sendSplitTestChunk(
                connection = connection,
                epOut = epOut,
                shortKey = "B",
                chunkLabel = "Split Chunk B",
                chunk = chunkB,
                dstAddr = 0x00007840,
                useUsbRequestUrb = useUsbRequestUrb,
            )
            statusB = if (okB) "B ok" else "B FAIL"
            if (!okB) return

            val chunkC = fw.ilmBody.copyOfRange(0x7FC0, 0x7FC0 + 2048)
            val okC = sendSplitTestChunk(
                connection = connection,
                epOut = epOut,
                shortKey = "C",
                chunkLabel = "Split Chunk C",
                chunk = chunkC,
                dstAddr = 0x00008000,
                useUsbRequestUrb = useUsbRequestUrb,
            )
            statusC = if (okC) "C ok" else "C FAIL"
            if (!okC) return

            allOk = true
            _uiState.update {
                it.copy(
                    firmwareState = it.firmwareState.copy(
                        isUploading = false,
                        statusNote = "Split test: $statusA / $statusB / $statusC",
                    ),
                    phase = SwitchPhase.SwitchedToWifi(summary),
                )
            }
        } finally {
            val resultLine = "$statusA / $statusB / $statusC"
            appendLog(
                if (allOk) LogLevel.SUCCESS else LogLevel.ERROR,
                "Split test result: $resultLine",
                "A=0x00000040..0x0000083F (2048B) | B=0x00007840..0x00007FFF (1984B) | C=0x00008000..0x000087FF (2048B)",
            )
            if (!allOk) {
                _uiState.update {
                    it.copy(
                        firmwareState = it.firmwareState.copy(
                            isUploading = false,
                            statusNote = "Split test: $resultLine",
                        ),
                    )
                }
            }
        }
    }

    private suspend fun sendSplitTestChunk(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        shortKey: String,
        chunkLabel: String,
        chunk: ByteArray,
        dstAddr: Int,
        useUsbRequestUrb: Boolean,
    ): Boolean {
        val lenAligned = Mt7601uProtocol.roundUp4(chunk.size)
        val packet = Mt7601uProtocol.buildDmaFwChunkPacket(chunk)
        val txdWord = Mt7601uProtocol.decodeLe32(packet, 0)
        val dstEndInclusive = dstAddr + chunk.size - 1
        val dstEndExclusive = dstAddr + chunk.size
        val dstRange = "0x%08X..0x%08X (end=0x%08X)".format(dstAddr, dstEndInclusive, dstEndExclusive)

        appendLog(
            LogLevel.STEP,
            "$chunkLabel ($shortKey): len=${chunk.size} B (aligned=$lenAligned B, pkt=${packet.size} B) -> dst=$dstRange, TXD=0x%08X".format(
                txdWord,
            ),
        )

        if (!writeMt7601uVendorSingle(
                connection = connection,
                req = Mt7601uProtocol.MT_VEND_WRITE_FCE,
                reqLabel = "MT_VEND_WRITE_FCE",
                regName = "MT_FCE_DMA_ADDR",
                offset = Mt7601uProtocol.MT_FCE_DMA_ADDR,
                value32 = dstAddr,
            )
        ) {
            failFirmwareUpload("$chunkLabel ($shortKey) failed writing MT_FCE_DMA_ADDR [dst=$dstRange]", null)
            return false
        }

        val dmaLenVal = lenAligned shl 16
        if (!writeMt7601uVendorSingle(
                connection = connection,
                req = Mt7601uProtocol.MT_VEND_WRITE_FCE,
                reqLabel = "MT_VEND_WRITE_FCE",
                regName = "MT_FCE_DMA_LEN",
                offset = Mt7601uProtocol.MT_FCE_DMA_LEN,
                value32 = dmaLenVal,
            )
        ) {
            failFirmwareUpload("$chunkLabel ($shortKey) failed writing MT_FCE_DMA_LEN [dst=$dstRange]", null)
            return false
        }

        val bulkRet = sendBulkOutPacket(
            connection = connection,
            epOut = epOut,
            packet = packet,
            chunkLabel = chunkLabel,
            useUsbRequestUrb = useUsbRequestUrb,
        )
        if (bulkRet != packet.size) {
            failFirmwareUpload(
                "$chunkLabel ($shortKey) bulk OUT failed [dst=$dstRange] (ret=$bulkRet, expected=${packet.size})",
                null,
            )
            return false
        }

        delay(30)

        val descRead = readMt7601uRegister(
            connection = connection,
            registerName = "MT_TX_CPU_FROM_FCE_CPU_DESC_IDX",
            offset = Mt7601uProtocol.MT_TX_CPU_FROM_FCE_CPU_DESC_IDX,
            maxAttempts = 2,
            retryDelayMs = 50L,
        )
        if (descRead.decodedValue == null) {
            failFirmwareUpload(
                "$chunkLabel ($shortKey) FAILED on read MT_TX_CPU_FROM_FCE_CPU_DESC_IDX [dst=$dstRange]",
                descRead.error,
            )
            return false
        }

        val nextIdx = descRead.decodedValue + 1
        if (!writeMt7601uReg32(
                connection = connection,
                regName = "MT_TX_CPU_FROM_FCE_CPU_DESC_IDX",
                offset = Mt7601uProtocol.MT_TX_CPU_FROM_FCE_CPU_DESC_IDX,
                value32 = nextIdx,
            )
        ) {
            failFirmwareUpload(
                "$chunkLabel ($shortKey) failed writing MT_TX_CPU_FROM_FCE_CPU_DESC_IDX [dst=$dstRange]",
                null,
            )
            return false
        }

        val deadlineMs = System.currentTimeMillis() + Mt7601uProtocol.MCU_POLL_TIMEOUT_MS
        var ready = false
        var reg1PollCount = 0
        while (true) {
            reg1PollCount++
            val reg1 = readMt7601uRegister(
                connection = connection,
                registerName = "MT_MCU_COM_REG1 (poll #$reg1PollCount)",
                offset = Mt7601uProtocol.MT_MCU_COM_REG1,
                logSuccess = reg1PollCount == 1,
                maxAttempts = 2,
                retryDelayMs = 50L,
            )
            val v = reg1.decodedValue
            if (v == null) {
                failFirmwareUpload(
                    "$chunkLabel ($shortKey) FAILED on read MT_MCU_COM_REG1 [dst=$dstRange]",
                    reg1.error,
                )
                return false
            }
            if ((v and Mt7601uProtocol.MT_MCU_COM_REG1_FW_READY_BIT) != 0) {
                appendLog(
                    LogLevel.RX,
                    "MT_MCU_COM_REG1 (0x0734) = ${reg1.valueHex()} -> BIT(31) ACK (poll #$reg1PollCount)",
                )
                ready = true
                break
            }
            if (System.currentTimeMillis() >= deadlineMs) break
            delay(10)
        }
        if (!ready) {
            failFirmwareUpload(
                "$chunkLabel ($shortKey) FAILED: timed out waiting for MT_MCU_COM_REG1 BIT(31) [dst=$dstRange]",
                "MCU did not acknowledge chunk within ${Mt7601uProtocol.MCU_POLL_TIMEOUT_MS}ms.",
            )
            return false
        }

        delay(30)
        return true
    }

    private fun sendBulkOutPacket(
        connection: UsbDeviceConnection,
        epOut: UsbEndpoint,
        packet: ByteArray,
        chunkLabel: String,
        useUsbRequestUrb: Boolean,
    ): Int {
        if (!useUsbRequestUrb) {
            val bulkRet = connection.bulkTransfer(
                epOut,
                packet,
                packet.size,
                Mt7601uProtocol.MCU_FW_URB_TIMEOUT_MS,
            )
            appendLog(
                if (bulkRet == packet.size) LogLevel.TX else LogLevel.ERROR,
                "$chunkLabel bulkTransfer OUT ep 0x%02X -> $bulkRet / ${packet.size} B".format(epOut.address),
            )
            return bulkRet
        }

        val request = UsbRequest()
        try {
            if (!request.initialize(connection, epOut)) {
                appendLog(LogLevel.ERROR, "$chunkLabel UsbRequest.initialize() returned false")
                return -1
            }
            val directBuffer = ByteBuffer.allocateDirect(packet.size).apply {
                put(packet)
                flip()
            }
            val queued = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                request.queue(directBuffer)
            } else {
                @Suppress("DEPRECATION")
                request.queue(directBuffer, packet.size)
            }
            if (!queued) {
                appendLog(LogLevel.ERROR, "$chunkLabel UsbRequest.queue() returned false")
                return -1
            }
            val completed = try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    connection.requestWait(Mt7601uProtocol.MCU_FW_URB_TIMEOUT_MS.toLong())
                } else {
                    connection.requestWait()
                }
            } catch (te: TimeoutException) {
                runCatching { request.cancel() }
                appendLog(
                    LogLevel.ERROR,
                    "$chunkLabel UsbRequest.requestWait timed out (${Mt7601uProtocol.MCU_FW_URB_TIMEOUT_MS}ms)",
                    te.message,
                )
                return -1
            }
            if (completed != request) {
                appendLog(
                    LogLevel.ERROR,
                    "$chunkLabel UsbRequest.requestWait returned ${if (completed == null) "null" else "mismatched request"}",
                )
                return -1
            }
            val sent = directBuffer.position()
            appendLog(
                if (sent == packet.size) LogLevel.TX else LogLevel.ERROR,
                "$chunkLabel UsbRequest OUT ep 0x%02X -> $sent / ${packet.size} B (URB)".format(epOut.address),
            )
            return sent
        } finally {
            runCatching { request.close() }
        }
    }

    private suspend fun writeMt7601uReg32(
        connection: UsbDeviceConnection,
        regName: String,
        offset: Int,
        value32: Int,
    ): Boolean = writeMt7601uVendorSingle(
        connection = connection,
        req = Mt7601uProtocol.MT_VEND_WRITE,
        reqLabel = "MT_VEND_WRITE",
        regName = regName,
        offset = offset,
        value32 = value32,
    )

    private suspend fun writeMt7601uVendorSingle(
        connection: UsbDeviceConnection,
        req: Int,
        reqLabel: String,
        regName: String,
        offset: Int,
        value32: Int,
    ): Boolean {
        val lo16 = value32 and 0xFFFF
        val hi16 = (value32 ushr 16) and 0xFFFF

        val retLo = controlTransferOutWithRetry(
            connection = connection,
            label = "WRITE $regName[lo] (addr=0x%04X, val=0x%08X, $reqLabel)".format(offset, value32),
            req = req,
            wValue = lo16,
            wIndex = offset,
            data = null,
        )
        if (retLo < 0) return false

        val retHi = controlTransferOutWithRetry(
            connection = connection,
            label = "WRITE $regName[hi] (addr=0x%04X, val=0x%08X, $reqLabel)".format(offset + 2, value32),
            req = req,
            wValue = hi16,
            wIndex = offset + 2,
            data = null,
        )
        return retHi >= 0
    }

    /**
     * Mirrors usb.c mt7601u_vendor_request(): retries up to MT_VEND_REQ_MAX_RETRY (10)
     * with MT_VEND_RETRY_DELAY_MS (5ms) between failures.
     */
    private suspend fun controlTransferOutWithRetry(
        connection: UsbDeviceConnection,
        label: String,
        req: Int,
        wValue: Int,
        wIndex: Int,
        data: ByteArray?,
    ): Int {
        val len = data?.size ?: 0
        var lastRet = -1
        for (attempt in 1..Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) {
            val ret = connection.controlTransfer(
                Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT,
                req,
                wValue,
                wIndex,
                data,
                len,
                Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
            )
            lastRet = ret
            if (ret >= 0) {
                val extra = if (data != null && data.isNotEmpty()) {
                    "\nPayload[0..15]: ${ScsiBotProtocol.formatHex(data.copyOfRange(0, minOf(16, data.size)))}"
                } else {
                    ""
                }
                appendLog(
                    LogLevel.TX,
                    "$label -> ret=$ret (try #$attempt)",
                    "bmRequestType=0x40, bRequest=0x%02X, wValue=0x%04X, wIndex=0x%04X, len=%d%s".format(
                        req,
                        wValue,
                        wIndex,
                        len,
                        extra,
                    ),
                )
                return ret
            }
            appendLog(
                LogLevel.WARN,
                "$label attempt #$attempt/${Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY} failed -> ret=$ret",
                "bmRequestType=0x40, bRequest=0x%02X, wValue=0x%04X, wIndex=0x%04X, len=%d".format(
                    req,
                    wValue,
                    wIndex,
                    len,
                ),
            )
            if (attempt < Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY) {
                delay(Mt7601uProtocol.MT_VEND_RETRY_DELAY_MS)
            }
        }
        appendLog(
            LogLevel.ERROR,
            "$label failed after ${Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY} tries -> ret=$lastRet",
        )
        return lastRet
    }

    private fun findInbandOutEndpoint(intf: UsbInterface): UsbEndpoint? {
        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                ep.direction == UsbConstants.USB_DIR_OUT
            ) {
                return ep
            }
        }
        return null
    }

    private fun failFirmwareUpload(message: String, detail: String?) {
        _uiState.update {
            it.copy(
                firmwareState = it.firmwareState.copy(
                    isUploading = false,
                    statusNote = message,
                ),
            )
        }
        failSwitch(message, detail)
        appendStepSummary(
            step = 3,
            passed = false,
            keyLine2 = message,
            keyLine3 = detail ?: "Firmware upload failed",
            statusLine4 = "COM_REG0=${_uiState.value.firmwareState.lastComReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"}",
            errorCode = message,
        )
    }

    private fun formatFirmwareSummary(cached: CachedFirmwareState): String {
        val img = cached.image
        return buildString {
            appendLine("Source: ${cached.sourceLabel}")
            appendLine("Path: ${cached.filePath}")
            appendLine("Size: ${img.totalSize} B | fw_ver=0x%04X build_ver=0x%04X build_time='%s'".format(
                img.fwVer,
                img.buildVer,
                img.buildTime,
            ))
            appendLine("ILM=${img.ilmLen} B (64B IVB + ${img.ilmBody.size} B code), DLM=${img.dlmLen} B")
            append("First 32B: ${img.firstBytesHex}")
        }
    }

    // ==================== STEP 2: MT7601U (148F:7601) INSPECTION & REGISTER READ ====================

    fun inspectMt7601uAndReadRegisters() {
        if (_uiState.value.sessionSnapshot.state != SessionConnectionState.IDLE) {
            appendLog(LogLevel.WARN, "Disconnect Step 17a persistent session before Step 2.")
            return
        }
        val manager = usbManager
        if (manager == null) {
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(2, false, "UsbManager unavailable", "ASIC=N/A | MAC_CSR0=N/A", "Aborted", "NO_USB_MANAGER")
            return
        }

        appendLog(LogLevel.STEP, "Step 2.1: Detecting MT7601U device (148F:7601)...")
        val device = findTargetWifiUsbDevice()
        if (device == null) {
            failSwitch(
                message = "MT7601U (148F:7601) not found",
                detail = "Connected USB devices: ${manager.deviceList.size}. Switch 148F:2878 first or plug in 148F:7601.",
            )
            appendStepSummary(2, false, "148F:7601 not found", "ASIC=N/A | MAC_CSR0=N/A", "Action: Run Step 1 first", "DEVICE_NOT_FOUND")
            return
        }

        appendLog(
            LogLevel.INFO,
            "Detected 148F:7601 at ${device.deviceName}",
            "Product=${device.productName ?: "N/A"}, Manufacturer=${device.manufacturerName ?: "N/A"}, Interfaces=${device.interfaceCount}",
        )

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Step 2.1b: Requesting USB Host permission for 148F:7601...")
            requestDevicePermission(device) {
                inspectMt7601uAndReadRegisters()
            }
            return
        }

        appendLog(LogLevel.INFO, "USB permission granted for 148F:7601")
        executeMt7601uProbe(manager, device)
    }

    private fun executeMt7601uProbe(manager: UsbManager, device: UsbDevice) {
        viewModelScope.launch {
            executeMt7601uProbeInternal(manager, device)
        }
    }

    private suspend fun executeMt7601uProbeInternal(
        manager: UsbManager,
        device: UsbDevice,
    ): Boolean {
        val summary = device.toSummary(true)
        _uiState.update { it.copy(phase = SwitchPhase.InspectingMt7601u(summary)) }

        return withContext(Dispatchers.IO) {
            var connection: UsbDeviceConnection? = null
            var claimedInterface: UsbInterface? = null

            try {
                if (device.interfaceCount == 0) {
                    failSwitch("148F:7601 reports 0 USB interfaces", null)
                    appendStepSummary(2, false, "interfaces=0", "ASIC=N/A | MAC_CSR0=N/A", "Aborted", "NO_INTERFACES")
                    return@withContext false
                }

                    val intf0 = device.getInterface(0)
                    val isVendorClass = intf0.interfaceClass == Mt7601uProtocol.VENDOR_INTERFACE_CLASS
                    appendLog(
                        if (isVendorClass) LogLevel.INFO else LogLevel.WARN,
                        "Interface 0: class=0x%02X sub=0x%02X proto=0x%02X (%s)".format(
                            intf0.interfaceClass,
                            intf0.interfaceSubclass,
                            intf0.interfaceProtocol,
                            if (isVendorClass) "Vendor-Specific 0xFF" else "Unexpected class",
                        ),
                        "Endpoint count = ${intf0.endpointCount} (expected ${Mt7601uProtocol.EXPECTED_ENDPOINT_COUNT})",
                    )

                    appendLog(LogLevel.STEP, "Step 2.2: Opening 148F:7601 and calling claimInterface(0, force=true)...")
                    connection = manager.openDevice(device)
                    if (connection == null) {
                        failSwitch(
                            message = "openDevice() returned null for 148F:7601",
                            detail = "Permission may have been revoked or device disconnected.",
                        )
                        appendStepSummary(2, false, "openDevice() returned null", "ASIC=N/A | MAC_CSR0=N/A", "Aborted", "OPEN_DEVICE_NULL")
                        return@withContext false
                    }
                    appendLog(LogLevel.INFO, "openDevice() succeeded (fd=${connection.fileDescriptor})")

                    val claimed = connection.claimInterface(intf0, true)
                    if (!claimed) {
                        failSwitch(
                            message = "claimInterface(interface 0, force=true) returned false",
                            detail = "Could not claim vendor-specific interface 0.",
                        )
                        appendStepSummary(2, false, "claimInterface failed", "ASIC=N/A | MAC_CSR0=N/A", "Aborted", "CLAIM_INTERFACE_FALSE")
                        return@withContext false
                    }
                    claimedInterface = intf0
                    appendLog(LogLevel.SUCCESS, "claimInterface(interface 0, force=true) -> true")

                    val endpoints = (0 until intf0.endpointCount).map { idx ->
                        val ep = intf0.getEndpoint(idx)
                        UsbEndpointSummary(
                            address = ep.address,
                            direction = ep.direction,
                            type = ep.type,
                            maxPacketSize = ep.maxPacketSize,
                        )
                    }

                    val endpointLines = endpoints.mapIndexed { idx, ep ->
                        "EP[$idx]: addr=${ep.addressHex()} · dir=${ep.directionLabel()} · type=${ep.typeLabel()} · maxPacket=${ep.maxPacketSize}B"
                    }.joinToString("\n")

                    appendLog(
                        if (endpoints.size == Mt7601uProtocol.EXPECTED_ENDPOINT_COUNT) LogLevel.SUCCESS else LogLevel.WARN,
                        "Interface 0 Endpoints (${endpoints.size} total):",
                        endpointLines.ifBlank { "No endpoints reported" },
                    )

                    appendLog(
                        LogLevel.STEP,
                        "Step 2.3: Reading MT7601U registers via vendor control request (mt7601u_rr)",
                        "bmRequestType=0xC0 (DIR_IN|VENDOR|DEVICE), bRequest=0x07 (MT_VEND_MULTI_READ), wValue=0x0000, len=4",
                    )

                    val asicRead = readMt7601uRegister(
                        connection = connection,
                        registerName = "MT_ASIC_VERSION",
                        offset = Mt7601uProtocol.MT_ASIC_VERSION,
                    )
                    val macRead = readMt7601uRegister(
                        connection = connection,
                        registerName = "MT_MAC_CSR0",
                        offset = Mt7601uProtocol.MT_MAC_CSR0,
                    )

                    val probeResult = Mt7601uProbeResult(
                        interfaceClass = intf0.interfaceClass,
                        interfaceSubclass = intf0.interfaceSubclass,
                        interfaceProtocol = intf0.interfaceProtocol,
                        endpoints = endpoints,
                        asicRead = asicRead,
                        macRead = macRead,
                    )

                    val updatedSummary = device.toSummary(true)
                    if (asicRead.error == null && macRead.error == null) {
                        val asicMatchNote = if (probeResult.isMt7601uAsicMatch) {
                            "Chip ID matches MT7601U (upper 16 bits == 0x7601)"
                        } else {
                            "Note: upper 16 bits != 0x7601 (got ${asicRead.valueHex()})"
                        }
                        appendLog(
                            LogLevel.SUCCESS,
                            "MT7601U register read complete — ASIC=${asicRead.valueHex()}, MAC=${macRead.valueHex()}",
                            asicMatchNote,
                        )
                        _uiState.update {
                            it.copy(
                                targetWifiDevice = updatedSummary,
                                mt7601uProbeResult = probeResult,
                                phase = SwitchPhase.Mt7601uInspected(updatedSummary, probeResult),
                            )
                        }
                        appendStepSummary(
                            step = 2,
                            passed = true,
                            keyLine2 = "ASIC=${asicRead.valueHex()} | MAC_CSR0=${macRead.valueHex()}",
                            keyLine3 = "endpoints=${endpoints.size} class=0x%02X/0x%02X/0x%02X".format(
                                intf0.interfaceClass,
                                intf0.interfaceSubclass,
                                intf0.interfaceProtocol,
                            ),
                            statusLine4 = "MT7601U ASIC match=${probeResult.isMt7601uAsicMatch}",
                            errorCode = "NONE",
                        )
                        true
                    } else {
                        val errSummary = listOfNotNull(asicRead.error, macRead.error).joinToString(" | ")
                        _uiState.update {
                            it.copy(
                                targetWifiDevice = updatedSummary,
                                mt7601uProbeResult = probeResult,
                            )
                        }
                        failSwitch(
                            message = "Failed reading MT7601U registers",
                            detail = errSummary,
                        )
                        appendStepSummary(
                            step = 2,
                            passed = false,
                            keyLine2 = "ASIC=${asicRead.valueHex()} | MAC_CSR0=${macRead.valueHex()}",
                            keyLine3 = "endpoints=${endpoints.size}",
                            statusLine4 = "Register read failed",
                            errorCode = errSummary,
                        )
                        false
                    }
                } catch (e: Exception) {
                    val errDetail = e.message ?: e::class.java.simpleName
                    failSwitch(
                        message = "MT7601U inspection exception: $errDetail",
                        detail = e.stackTraceToString().take(400),
                    )
                    appendStepSummary(2, false, "Step 2 exception", "ASIC=N/A | MAC_CSR0=N/A", "Aborted", errDetail)
                    false
                } finally {
                    if (connection != null && claimedInterface != null) {
                        val released = runCatching { connection.releaseInterface(claimedInterface) }.getOrNull()
                        appendLog(LogLevel.INFO, "releaseInterface(0) -> $released")
                    }
                    if (connection != null) {
                        runCatching { connection.close() }
                        appendLog(LogLevel.INFO, "UsbDeviceConnection closed")
                    }
                }
            }
    }

    private suspend fun readMt7601uRegister(
        connection: UsbDeviceConnection,
        registerName: String,
        offset: Int,
        logSuccess: Boolean = true,
        maxAttempts: Int = Mt7601uProtocol.MT_VEND_REQ_MAX_RETRY,
        retryDelayMs: Long = Mt7601uProtocol.MT_VEND_RETRY_DELAY_MS,
    ): Mt7601uRegisterRead {
        val buf = ByteArray(Mt7601uProtocol.MT_VEND_BUF_SIZE)
        var ret = -1
        for (attempt in 1..maxAttempts) {
            ret = connection.controlTransfer(
                Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_IN,
                Mt7601uProtocol.MT_VEND_MULTI_READ,
                0x0000,
                offset,
                buf,
                Mt7601uProtocol.MT_VEND_BUF_SIZE,
                Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
            )
            if (ret >= 0) break
            appendLog(
                LogLevel.WARN,
                "controlTransfer IN: $registerName attempt $attempt/$maxAttempts -> ret=$ret",
                "bmRequestType=0xC0, bRequest=0x07, wValue=0x0000, wIndex=0x%04X, len=4".format(offset),
            )
            if (attempt < maxAttempts) {
                delay(retryDelayMs)
            }
        }

        if (ret < 0) {
            val err = "$registerName controlTransfer IN returned $ret after $maxAttempts tries"
            appendLog(
                LogLevel.ERROR,
                err,
                "bmRequestType=0xC0, bRequest=0x07, wValue=0x0000, wIndex=0x%04X, len=4".format(offset),
            )
            return Mt7601uRegisterRead(
                registerName = registerName,
                offset = offset,
                bytesReturned = ret,
                rawBytes = null,
                decodedValue = null,
                error = err,
            )
        }

        val rawSlice = buf.copyOfRange(0, ret.coerceAtMost(buf.size))
        if (ret != Mt7601uProtocol.MT_VEND_BUF_SIZE) {
            val err = "$registerName wrong read size: $ret bytes (expected 4), raw=${ScsiBotProtocol.formatHex(rawSlice)}"
            appendLog(LogLevel.ERROR, err)
            return Mt7601uRegisterRead(
                registerName = registerName,
                offset = offset,
                bytesReturned = ret,
                rawBytes = rawSlice,
                decodedValue = null,
                error = err,
            )
        }

        val value = Mt7601uProtocol.decodeLe32(rawSlice)
        val valueHex = Mt7601uProtocol.formatU32Hex(value)
        val rawHex = ScsiBotProtocol.formatHex(rawSlice)
        if (logSuccess) {
            appendLog(
                LogLevel.RX,
                "controlTransfer IN: $registerName (0x%04X) = $valueHex (ret=$ret)".format(offset),
                "bmRequestType=0xC0, bRequest=0x07, wValue=0x0000, wIndex=0x%04X | Raw LE: $rawHex".format(offset),
            )
        }
        return Mt7601uRegisterRead(
            registerName = registerName,
            offset = offset,
            bytesReturned = ret,
            rawBytes = rawSlice,
            decodedValue = value,
        )
    }

    // ==================== STEP 1: MODE SWITCH (148F:2878 -> 148F:7601) ====================

    fun startStandardSwitch() {
        val standardCbw = ScsiBotProtocol.buildScsiStartStopCbw(
            tag = 0x00000001,
            immed = false,
            loEj = true,
            start = false,
        )
        runSwitchWithPayloads(
            label = "Standard SCSI Eject (START STOP UNIT, LoEj=1)",
            payloads = listOf(standardCbw),
        )
    }

    fun sendCustomMessage() {
        val state = _uiState.value
        val primaryParsed = ScsiBotProtocol.parseHexString(state.customHexInput)
        if (primaryParsed.isFailure) {
            val errMsg = primaryParsed.exceptionOrNull()?.message ?: "Invalid hex payload"
            appendLog(LogLevel.ERROR, "Invalid custom hex message", errMsg)
            _uiState.update {
                it.copy(phase = SwitchPhase.Failed("Invalid hex message", errMsg))
            }
            return
        }

        val payloads = mutableListOf(primaryParsed.getOrThrow())
        val secondaryRaw = state.secondaryHexInput?.trim().orEmpty()
        if (secondaryRaw.isNotEmpty()) {
            val secondaryParsed = ScsiBotProtocol.parseHexString(secondaryRaw)
            if (secondaryParsed.isFailure) {
                val errMsg = secondaryParsed.exceptionOrNull()?.message ?: "Invalid step-2 hex payload"
                appendLog(LogLevel.ERROR, "Invalid step-2 hex message", errMsg)
                _uiState.update {
                    it.copy(phase = SwitchPhase.Failed("Invalid step-2 hex message", errMsg))
                }
                return
            }
            payloads.add(secondaryParsed.getOrThrow())
        }

        runSwitchWithPayloads(
            label = "Custom / Alternate Message (${payloads.size} packet(s))",
            payloads = payloads,
        )
    }

    fun sendBotReset() {
        val manager = usbManager ?: return
        val device = findTargetMassStorageUsbDevice()
        if (device == null) {
            appendLog(LogLevel.ERROR, "Cannot send BOT Reset: 148F:2878 not attached")
            return
        }
        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Requesting USB permission before BOT Reset...")
            requestDevicePermission(device) { sendBotReset() }
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(phase = SwitchPhase.Switching) }
            withContext(Dispatchers.IO) {
                var connection: UsbDeviceConnection? = null
                var intf: UsbInterface? = null
                try {
                    if (device.interfaceCount == 0) {
                        failSwitch("Device has 0 USB interfaces", null)
                        return@withContext
                    }
                    intf = device.getInterface(0)
                    connection = manager.openDevice(device)
                    if (connection == null) {
                        failSwitch("openDevice() returned null", "Check USB permission or OTG connection.")
                        return@withContext
                    }
                    val claimed = connection.claimInterface(intf, true)
                    appendLog(LogLevel.STEP, "claimInterface(${intf.id}, force=true) -> $claimed")
                    if (!claimed) {
                        failSwitch("claimInterface(0, force=true) returned false", null)
                        return@withContext
                    }

                    appendLog(
                        LogLevel.TX,
                        "Sending BOT Mass Storage Reset (controlTransfer 0x21 / 0xFF, wIndex=${intf.id})",
                    )
                    val ret = connection.controlTransfer(
                        0x21,
                        0xFF,
                        0,
                        intf.id,
                        null,
                        0,
                        UsbTargetConstants.USB_BULK_TIMEOUT_MS,
                    )
                    if (ret < 0) {
                        failSwitch("BOT Reset controlTransfer failed (ret=$ret)", null)
                    } else {
                        appendLog(LogLevel.SUCCESS, "BOT Mass Storage Reset returned $ret")
                        _uiState.update { it.copy(phase = SwitchPhase.Idle) }
                    }
                } catch (e: Exception) {
                    failSwitch("BOT Reset exception: ${e.message}", e.stackTraceToString().take(400))
                } finally {
                    if (connection != null && intf != null) {
                        runCatching { connection.releaseInterface(intf) }
                    }
                    runCatching { connection?.close() }
                }
            }
        }
    }

    fun selectPreset(preset: SwitchMessagePreset) {
        _uiState.update {
            it.copy(
                selectedPresetId = preset.id,
                customHexInput = preset.hexPayload,
                secondaryHexInput = preset.secondaryHexPayload,
            )
        }
        appendLog(
            LogLevel.INFO,
            "Loaded preset: ${preset.name}",
            preset.description,
        )
    }

    fun updateCustomHexInput(value: String) {
        _uiState.update {
            it.copy(
                selectedPresetId = "custom",
                customHexInput = value,
            )
        }
    }

    fun updateSecondaryHexInput(value: String?) {
        _uiState.update {
            it.copy(
                selectedPresetId = "custom",
                secondaryHexInput = value?.ifBlank { null },
            )
        }
    }

    fun toggleAlternateComposer() {
        _uiState.update { it.copy(showAlternateComposer = !it.showAlternateComposer) }
    }

    // ==================== GITHUB AUTO-UPDATE ====================

    fun checkForAppUpdates(manual: Boolean = true) {
        if (_uiState.value.updateState.isChecking || _uiState.value.updateState.isDownloadingApk) return
        val nowMs = System.currentTimeMillis()
        val persistedRlUntil = GitHubRepoConfig.getRateLimitResetUntilMs(appContext)
        if (!manual && persistedRlUntil > nowMs) {
            val mins = GitHubRepoConfig.formatRateLimitRemainingMinutes(persistedRlUntil, nowMs)
            _uiState.update { cur ->
                cur.copy(
                    updateState = cur.updateState.copy(
                        isChecking = false,
                        isRateLimited = true,
                        rateLimitResetUntilMs = persistedRlUntil,
                        rateLimitRemainingMin = mins,
                        errorKind = UpdateErrorKind.NONE,
                        statusMessage = GitHubRepoConfig.formatRateLimitMessage(persistedRlUntil, nowMs),
                    ),
                )
            }
            return
        }

        _uiState.update {
            it.copy(
                updateState = it.updateState.copy(
                    isChecking = true,
                    errorKind = UpdateErrorKind.NONE,
                    lastHttpStatusCode = null,
                    rateLimitRemaining = null,
                    lastErrorWasManual = false,
                    isNoticeDismissed = false,
                    preInstallVerification = null,
                    lastInstallerStatusCode = null,
                    lastInstallerStatusMessage = null,
                    installFailureReport = null,
                    statusMessage = if (it.updateState.isRateLimited && persistedRlUntil > nowMs) {
                        GitHubRepoConfig.formatRateLimitMessage(persistedRlUntil, nowMs)
                    } else {
                        "Checking ${GitHubRepoConfig.PRIMARY_REPO} releases..."
                    },
                ),
            )
        }

        viewModelScope.launch {
            when (val outcome = GitHubRepoConfig.checkLatestUpdate(appContext, manual = manual)) {
                is GitHubUpdateOutcome.Success -> {
                    val label = "v${outcome.cleanVersionLabel}"
                    if (!outcome.fromCache && (manual || outcome.updateAvailable)) {
                        appendLog(
                            if (outcome.updateAvailable) LogLevel.SUCCESS else LogLevel.INFO,
                            if (outcome.updateAvailable) {
                                "Update available $label (${outcome.repoFullName})"
                            } else {
                                "Up to date: installed v${BuildConfig.VERSION_NAME}, latest $label (${outcome.repoFullName})"
                            },
                            outcome.releaseNotes,
                        )
                    }
                    val canInstall = ApkUpdateInstaller.canRequestPackageInstalls(appContext)
                    val curUpd = _uiState.value.updateState
                    val assetReadyNow = outcome.assetReady
                    val nextCooldown = if (outcome.updateAvailable && !assetReadyNow) {
                        val prev = UpdateCooldownState(
                            isComingSoon = curUpd.isUpdateComingSoon,
                            retryCount = curUpd.comingSoonRetryCount,
                            untilMs = curUpd.comingSoonUntilMs,
                            remainingSec = curUpd.comingSoonRemainingSec,
                        )
                        UpdateCooldownStateMachine.onAssetNotReady(prev, System.currentTimeMillis())
                    } else {
                        UpdateCooldownStateMachine.onAssetReady()
                    }
                    if (!outcome.fromCache && outcome.updateAvailable && !assetReadyNow) {
                        val wfPart = outcome.workflowRunStatus?.let { " (build: $it)" }.orEmpty()
                        appendLog(
                            LogLevel.INFO,
                            "Update $label detected but APK asset not ready yet$wfPart; retrying in ${UpdateCooldownStateMachine.formatCountdown(nextCooldown.remainingSec)}",
                        )
                    }
                    _uiState.update { cur ->
                        cur.copy(
                            latestFailureReport = if (cur.latestFailureReport?.failingItem?.startsWith("GitHub") == true ||
                                cur.latestFailureReport?.failingItem?.startsWith("APK") == true
                            ) {
                                null
                            } else {
                                cur.latestFailureReport
                            },
                            updateState = cur.updateState.copy(
                                isChecking = false,
                                isInstallingApk = false,
                                needsUnknownSourcesPermission = !canInstall,
                                updateAvailable = outcome.updateAvailable,
                                sourceRepo = outcome.repoFullName,
                                remoteIdentifier = outcome.remoteIdentifier,
                                releaseTag = outcome.releaseTag,
                                cleanVersionLabel = outcome.cleanVersionLabel,
                                parsedVersionCode = outcome.parsedVersionCode,
                                commitShaShort = outcome.releaseTag,
                                commitMessage = outcome.releaseNotes,
                                publishedAt = outcome.publishedAt,
                                downloadUrl = outcome.downloadUrl,
                                hasDirectApkAsset = outcome.hasDirectApkAsset,
                                apkSizeBytes = outcome.apkSizeBytes,
                                expectedApkSha256 = outcome.expectedApkSha256,
                                assetReady = assetReadyNow,
                                isUpdateComingSoon = nextCooldown.isComingSoon,
                                comingSoonRetryCount = nextCooldown.retryCount,
                                comingSoonUntilMs = nextCooldown.untilMs,
                                comingSoonRemainingSec = nextCooldown.remainingSec,
                                workflowRunStatus = outcome.workflowRunStatus,
                                certWarningMessage = null,
                                errorKind = UpdateErrorKind.NONE,
                                lastHttpStatusCode = null,
                                rateLimitRemaining = null,
                                isRateLimited = false,
                                rateLimitResetUntilMs = 0L,
                                rateLimitRemainingMin = 0L,
                                updateSourceLabel = outcome.sourceLabel,
                                lastCheckedAtMs = outcome.checkedAtMs,
                                lastErrorWasManual = false,
                                isNoticeDismissed = false,
                                preInstallVerification = null,
                                lastInstallerStatusCode = null,
                                lastInstallerStatusMessage = null,
                                installFailureReport = null,
                                statusMessage = when {
                                    outcome.updateAvailable && !assetReadyNow -> {
                                        val wfPart = outcome.workflowRunStatus?.let { " · build: $it" }.orEmpty()
                                        "Update coming soon ($label is still uploading$wfPart)"
                                    }
                                    outcome.updateAvailable -> "Update available $label (${outcome.repoFullName})"
                                    outcome.fromCache -> "Up to date (v${BuildConfig.VERSION_NAME} · latest $label, cached)"
                                    else -> "Up to date (v${BuildConfig.VERSION_NAME} · latest $label)"
                                },
                            ),
                        )
                    }
                    if (nextCooldown.isComingSoon) {
                        startUpdateCooldownTicker()
                    } else {
                        updateCooldownJob?.cancel()
                        updateCooldownJob = null
                    }
                }

                is GitHubUpdateOutcome.RateLimited -> {
                    // Log rate-limit warning strictly ONCE per reset window.
                    if (outcome.shouldLogWarning) {
                        appendLog(
                            LogLevel.WARN,
                            "Update check paused: ${outcome.message}",
                            "HTTP ${outcome.httpStatusCode ?: 429} · paused until reset window",
                        )
                    }
                    updateCooldownJob?.cancel()
                    updateCooldownJob = null
                    val last = outcome.lastKnownResult
                    _uiState.update { cur ->
                        val prev = cur.updateState
                        cur.copy(
                            updateState = prev.copy(
                                isChecking = false,
                                // Keep the last known result visible!
                                updateAvailable = last?.updateAvailable ?: prev.updateAvailable,
                                sourceRepo = last?.repoFullName ?: prev.sourceRepo,
                                remoteIdentifier = last?.remoteIdentifier ?: prev.remoteIdentifier,
                                releaseTag = last?.releaseTag ?: prev.releaseTag,
                                cleanVersionLabel = last?.cleanVersionLabel ?: prev.cleanVersionLabel,
                                parsedVersionCode = last?.parsedVersionCode ?: prev.parsedVersionCode,
                                downloadUrl = last?.downloadUrl ?: prev.downloadUrl,
                                hasDirectApkAsset = last?.hasDirectApkAsset ?: prev.hasDirectApkAsset,
                                apkSizeBytes = last?.apkSizeBytes ?: prev.apkSizeBytes,
                                expectedApkSha256 = last?.expectedApkSha256 ?: prev.expectedApkSha256,
                                assetReady = last?.assetReady ?: prev.assetReady,
                                // Calm cooldown state instead of a red error
                                errorKind = UpdateErrorKind.NONE,
                                isRateLimited = true,
                                rateLimitResetUntilMs = outcome.resetUntilMs,
                                rateLimitRemainingMin = outcome.remainingMinutes,
                                lastHttpStatusCode = outcome.httpStatusCode,
                                rateLimitRemaining = outcome.rateLimitRemaining,
                                lastErrorWasManual = false,
                                isNoticeDismissed = false,
                                installFailureReport = null,
                                statusMessage = outcome.message,
                            ),
                        )
                    }
                }

                is GitHubUpdateOutcome.Error -> {
                    if (manual) {
                        appendLog(LogLevel.WARN, "GitHub update check failed", outcome.message)
                    }
                    // Keep background startup check errors off Home (silent), only show full panel on manual check or install failure
                    _uiState.update { cur ->
                        cur.copy(
                            updateState = cur.updateState.copy(
                                isChecking = false,
                                isRateLimited = false,
                                errorKind = outcome.errorKind,
                                lastHttpStatusCode = outcome.httpStatusCode,
                                rateLimitRemaining = outcome.rateLimitRemaining,
                                lastErrorWasManual = manual,
                                isNoticeDismissed = false,
                                installFailureReport = null,
                                statusMessage = outcome.message,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun startUpdateCooldownTicker() {
        updateCooldownJob?.cancel()
        updateCooldownJob = viewModelScope.launch {
            while (isActive) {
                delay(1000L)
                val upd = _uiState.value.updateState
                val curCooldown = UpdateCooldownState(
                    isComingSoon = upd.isUpdateComingSoon,
                    retryCount = upd.comingSoonRetryCount,
                    untilMs = upd.comingSoonUntilMs,
                    remainingSec = upd.comingSoonRemainingSec,
                )
                val (next, expired) = UpdateCooldownStateMachine.tick(curCooldown, System.currentTimeMillis())
                _uiState.update { st ->
                    st.copy(
                        updateState = st.updateState.copy(
                            comingSoonRemainingSec = next.remainingSec,
                            comingSoonUntilMs = next.untilMs,
                        ),
                    )
                }
                if (expired) {
                    checkForAppUpdates(manual = false)
                    break
                }
            }
        }
    }

    fun dismissUpdateNotice() {
        _uiState.update {
            it.copy(updateState = it.updateState.copy(isNoticeDismissed = true))
        }
    }

    fun dismissUpdatedBanner() {
        GitHubRepoConfig.clearUpdatedBanner(appContext)
        _uiState.update {
            it.copy(updateState = it.updateState.copy(updatedToVersionLabel = null))
        }
    }

    fun setAutoUpdateEnabled(enabled: Boolean) {
        GitHubRepoConfig.setAutoCheckEnabled(appContext, enabled)
        _uiState.update {
            it.copy(updateState = it.updateState.copy(autoCheckEnabled = enabled))
        }
        if (enabled) {
            checkForAppUpdates(manual = false)
        }
    }

    fun setUpdateDialogVisible(visible: Boolean) {
        val canInstall = ApkUpdateInstaller.canRequestPackageInstalls(appContext)
        _uiState.update {
            it.copy(
                updateState = it.updateState.copy(
                    showUpdateDialog = visible,
                    needsUnknownSourcesPermission = !canInstall,
                ),
            )
        }
    }

    fun refreshInstallPermissionState() {
        val canInstall = ApkUpdateInstaller.canRequestPackageInstalls(appContext)
        _uiState.update { cur ->
            val upd = cur.updateState
            val clearPermError = canInstall && upd.errorKind == UpdateErrorKind.INSTALLER_PERMISSION
            cur.copy(
                updateState = upd.copy(
                    needsUnknownSourcesPermission = !canInstall,
                    errorKind = if (clearPermError) UpdateErrorKind.NONE else upd.errorKind,
                    installFailureReport = if (clearPermError) null else upd.installFailureReport,
                    statusMessage = if (clearPermError) "Ready to install APK update." else upd.statusMessage,
                ),
            )
        }
    }

    fun openUnknownSourcesSettings() {
        runCatching {
            val intent = ApkUpdateInstaller.buildUnknownAppSourcesSettingsIntent(appContext)
            appContext.startActivity(intent)
        }.onFailure { err ->
            val msg = "Unable to open Install unknown apps settings: ${err.message}"
            appendLog(LogLevel.ERROR, msg)
            val canInstall = ApkUpdateInstaller.canRequestPackageInstalls(appContext)
            val report = ApkInstallDiagnostics.analyzeInstallFailure(
                preCheck = _uiState.value.updateState.preInstallVerification,
                installerStatus = null,
                installerStatusMessage = null,
                canRequestPackageInstalls = canInstall,
                fallbackErrorText = msg,
            )
            _uiState.update {
                it.copy(
                    updateState = it.updateState.copy(
                        needsUnknownSourcesPermission = !canInstall,
                        errorKind = UpdateErrorKind.INSTALLER_PERMISSION,
                        lastErrorWasManual = true,
                        installFailureReport = report,
                        statusMessage = msg,
                    ),
                )
            }
        }
    }

    fun downloadAndInstallUpdate() {
        val upd = _uiState.value.updateState
        if (!upd.updateAvailable || upd.isDownloadingApk || upd.isInstallingApk) return
        if (upd.isUpdateComingSoon || !upd.assetReady) {
            appendLog(LogLevel.INFO, "Update download blocked: APK asset not ready yet (Update coming soon)")
            return
        }

        val canInstall = ApkUpdateInstaller.canRequestPackageInstalls(appContext)
        if (!canInstall) {
            val report = ApkInstallDiagnostics.analyzeInstallFailure(
                preCheck = null,
                installerStatus = null,
                installerStatusMessage = null,
                canRequestPackageInstalls = false,
                fallbackErrorText = "Allow 'Install unknown apps' to install updates.",
            )
            _uiState.update {
                it.copy(
                    updateState = it.updateState.copy(
                        needsUnknownSourcesPermission = true,
                        errorKind = UpdateErrorKind.INSTALLER_PERMISSION,
                        lastErrorWasManual = true,
                        installFailureReport = report,
                        statusMessage = "Allow 'Install unknown apps' to install updates.",
                    ),
                )
            }
            openUnknownSourcesSettings()
            return
        }

        if (!upd.hasDirectApkAsset) {
            markUpdateDownloadOpened()
            return
        }

        _uiState.update {
            it.copy(
                updateState = it.updateState.copy(
                    isDownloadingApk = true,
                    isInstallingApk = false,
                    downloadProgressPercent = 0,
                    errorKind = UpdateErrorKind.NONE,
                    preInstallVerification = null,
                    lastInstallerStatusCode = null,
                    lastInstallerStatusMessage = null,
                    installFailureReport = null,
                    certWarningMessage = null,
                    statusMessage = "Downloading v${upd.cleanVersionLabel ?: "update"} APK...",
                ),
            )
        }
        viewModelScope.launch {
            val res = ApkUpdateInstaller.downloadApk(
                context = appContext,
                downloadUrl = upd.downloadUrl,
                versionLabel = upd.cleanVersionLabel ?: upd.releaseTag ?: "update",
                expectedSizeBytes = upd.apkSizeBytes,
                expectedSha256 = upd.expectedApkSha256,
                onProgressPercent = { pct ->
                    _uiState.update { cur ->
                        cur.copy(
                            updateState = cur.updateState.copy(
                                downloadProgressPercent = pct,
                                statusMessage = "Downloading APK... $pct%",
                            ),
                        )
                    }
                },
            )
            res.fold(
                onSuccess = { apkFile ->
                    appendLog(LogLevel.SUCCESS, "Update APK downloaded (${apkFile.length()} B)", apkFile.name)
                    val cacheBytes = withContext(Dispatchers.IO) {
                        ApkUpdateInstaller.getUpdateCacheSizeBytes(appContext)
                    }
                    _uiState.update { cur ->
                        cur.copy(
                            updateState = cur.updateState.copy(
                                isDownloadingApk = false,
                                downloadProgressPercent = 100,
                                downloadedApkPath = apkFile.absolutePath,
                                errorKind = UpdateErrorKind.NONE,
                                installFailureReport = null,
                                updateCacheSizeBytes = cacheBytes,
                                statusMessage = "Verifying APK checks...",
                            ),
                        )
                    }
                    installApkFile(apkFile)
                },
                onFailure = { err ->
                    val errMsg = err.message ?: ApkInstallVerifier.INCOMPLETE_DOWNLOAD_MESSAGE
                    appendLog(LogLevel.ERROR, "APK download failed", errMsg)
                    val (cleanupReport, remainingCache) = withContext(Dispatchers.IO) {
                        val rep = ApkUpdateInstaller.cleanupUpdateCacheWithReport(appContext)
                        rep to ApkUpdateInstaller.getUpdateCacheSizeBytes(appContext)
                    }
                    if (cleanupReport.deletedFiles.isNotEmpty()) {
                        appendLog(
                            LogLevel.INFO,
                            "Cleaned failed download (${ApkUpdateInstaller.formatCacheSizeBytes(cleanupReport.bytesFreed)})",
                            "Deleted: ${cleanupReport.deletedFiles.joinToString(", ")}",
                        )
                    }
                    val report = ApkInstallDiagnostics.analyzeInstallFailure(
                        preCheck = null,
                        installerStatus = null,
                        installerStatusMessage = null,
                        canRequestPackageInstalls = ApkUpdateInstaller.canRequestPackageInstalls(appContext),
                        fallbackErrorText = errMsg,
                    )
                    _uiState.update { cur ->
                        cur.copy(
                            updateState = cur.updateState.copy(
                                isDownloadingApk = false,
                                downloadedApkPath = null,
                                updateCacheSizeBytes = remainingCache,
                                errorKind = UpdateErrorKind.DOWNLOAD_FAILED,
                                lastErrorWasManual = true,
                                installFailureReport = report,
                                statusMessage = errMsg,
                            ),
                        )
                    }
                },
            )
        }
    }

    fun installDownloadedApk() {
        val path = _uiState.value.updateState.downloadedApkPath ?: return
        val file = File(path)
        if (!file.exists()) {
            downloadAndInstallUpdate()
            return
        }
        installApkFile(file)
    }

    fun openSystemInstallerForDownloadedApk() {
        val path = _uiState.value.updateState.downloadedApkPath ?: return
        val file = File(path)
        if (!file.exists()) {
            _uiState.update {
                it.copy(
                    updateState = it.updateState.copy(
                        downloadedApkPath = null,
                        systemInstallerFallbackMessage = null,
                        errorKind = UpdateErrorKind.INSTALL_FAILED,
                        lastErrorWasManual = true,
                        statusMessage = "Downloaded update file is missing. Download it again.",
                    ),
                )
            }
            return
        }
        val preCheckPassed = _uiState.value.updateState.preInstallVerification?.passed == true
        if (!preCheckPassed) {
            installApkFile(file)
            return
        }
        val launchRes = ApkUpdateInstaller.launchSystemInstaller(appContext, file)
        launchRes.onSuccess {
            appendLog(LogLevel.INFO, "Opened system package installer for verified APK")
            _uiState.update {
                it.copy(
                    updateState = it.updateState.copy(
                        systemInstallerFallbackMessage = ApkUpdateInstaller.SYSTEM_INSTALLER_FALLBACK_MESSAGE,
                    ),
                )
            }
        }.onFailure { err ->
            val errMsg = "Could not open system installer: ${err.message ?: err::class.java.simpleName}"
            appendLog(LogLevel.ERROR, errMsg)
            _uiState.update {
                it.copy(
                    updateState = it.updateState.copy(
                        errorKind = UpdateErrorKind.INSTALL_FAILED,
                        lastErrorWasManual = true,
                        statusMessage = errMsg,
                    ),
                )
            }
        }
    }

    private fun installApkFile(apkFile: File) {
        val upd = _uiState.value.updateState
        viewModelScope.launch {
            val (canInstall, preCheck) = withContext(Dispatchers.IO) {
                val allowed = ApkUpdateInstaller.canRequestPackageInstalls(appContext)
                val check = ApkInstallVerifier.verifyPreInstall(
                    context = appContext,
                    apkFile = apkFile,
                    expectedAssetSizeBytes = upd.apkSizeBytes,
                    expectedSha256 = upd.expectedApkSha256,
                    installedVersionCode = BuildConfig.VERSION_CODE.toLong(),
                    canRequestPackageInstalls = allowed,
                )
                allowed to check
            }

            if (!canInstall) {
                val report = ApkInstallDiagnostics.analyzeInstallFailure(
                    preCheck = preCheck,
                    installerStatus = null,
                    installerStatusMessage = null,
                    canRequestPackageInstalls = false,
                    fallbackErrorText = "Enable 'Install unknown apps' to finish installing.",
                )
                _uiState.update {
                    it.copy(
                        updateState = it.updateState.copy(
                            needsUnknownSourcesPermission = true,
                            errorKind = UpdateErrorKind.INSTALLER_PERMISSION,
                            lastErrorWasManual = true,
                            preInstallVerification = preCheck,
                            installFailureReport = report,
                            statusMessage = "Enable 'Install unknown apps' to finish installing.",
                        ),
                    )
                }
                openUnknownSourcesSettings()
                return@launch
            }

            if (!preCheck.passed) {
                val failMsg = preCheck.firstFailureMessage ?: ApkInstallVerifier.INCOMPLETE_DOWNLOAD_MESSAGE
                val (cleanupReport, remainingCache) = withContext(Dispatchers.IO) {
                    val rep = ApkUpdateInstaller.cleanupUpdateCacheWithReport(appContext)
                    rep to ApkUpdateInstaller.getUpdateCacheSizeBytes(appContext)
                }
                if (cleanupReport.deletedFiles.isNotEmpty()) {
                    appendLog(
                        LogLevel.INFO,
                        "Deleted invalid update APK (${ApkUpdateInstaller.formatCacheSizeBytes(cleanupReport.bytesFreed)})",
                        "Deleted: ${cleanupReport.deletedFiles.joinToString(", ")}",
                    )
                }
                val report = ApkInstallDiagnostics.analyzeInstallFailure(
                    preCheck = preCheck,
                    installerStatus = null,
                    installerStatusMessage = null,
                    canRequestPackageInstalls = true,
                    fallbackErrorText = failMsg,
                )
                appendLog(LogLevel.ERROR, "APK pre-install check failed", failMsg)
                _uiState.update {
                    it.copy(
                        updateState = it.updateState.copy(
                            needsUnknownSourcesPermission = false,
                            isInstallingApk = false,
                            downloadedApkPath = null,
                            updateCacheSizeBytes = remainingCache,
                            errorKind = UpdateErrorKind.PRECHECK_FAILED,
                            lastErrorWasManual = true,
                            preInstallVerification = preCheck,
                            installFailureReport = report,
                            certWarningMessage = null,
                            statusMessage = failMsg,
                        ),
                    )
                }
                return@launch
            }

            if (preCheck.certUnreadableWarning && !preCheck.warningMessage.isNullOrBlank()) {
                appendLog(LogLevel.WARN, "APK signature warning (install allowed)", preCheck.warningMessage)
            }

            GitHubRepoConfig.recordPendingUpdateTarget(
                context = appContext,
                versionCode = upd.parsedVersionCode ?: preCheck.downloadedVersionCode?.toInt(),
                versionLabel = upd.cleanVersionLabel ?: upd.releaseTag,
            )

            _uiState.update {
                it.copy(
                    updateState = it.updateState.copy(
                        needsUnknownSourcesPermission = false,
                        isInstallingApk = true,
                        errorKind = UpdateErrorKind.NONE,
                        preInstallVerification = preCheck,
                        lastInstallerStatusCode = null,
                        lastInstallerStatusMessage = null,
                        installFailureReport = null,
                        certWarningMessage = preCheck.warningMessage,
                        systemInstallerFallbackMessage = null,
                        statusMessage = if (preCheck.certUnreadableWarning && !preCheck.warningMessage.isNullOrBlank()) {
                            preCheck.warningMessage
                        } else {
                            "Installing v${upd.cleanVersionLabel ?: "update"} via PackageInstaller..."
                        },
                    ),
                )
            }

            val sessionResult = ApkUpdateInstaller.installViaPackageInstallerSession(appContext, apkFile)
            sessionResult.fold(
                onSuccess = { sessionId ->
                    activeInstallSessionId = sessionId
                    appendLog(LogLevel.INFO, "PackageInstaller session committed (id=$sessionId)")
                },
                onFailure = { err ->
                    activeInstallSessionId = -1
                    val msg = "PackageInstaller failed: ${err.message ?: err::class.java.simpleName}"
                    appendLog(LogLevel.ERROR, msg)
                    val stillCanInstall = ApkUpdateInstaller.canRequestPackageInstalls(appContext)
                    val report = ApkInstallDiagnostics.analyzeInstallFailure(
                        preCheck = preCheck,
                        installerStatus = null,
                        installerStatusMessage = err.message,
                        canRequestPackageInstalls = stillCanInstall,
                        fallbackErrorText = msg,
                    )
                    val hasVerifiedFile = preCheck.passed && apkFile.exists()
                    val launchedFallback = if (hasVerifiedFile) {
                        val fbRes = ApkUpdateInstaller.launchSystemInstaller(appContext, apkFile)
                        if (fbRes.isSuccess) {
                            appendLog(LogLevel.WARN, "Launched system package installer fallback after PackageInstaller session error")
                        } else {
                            appendLog(LogLevel.ERROR, "System installer fallback failed", fbRes.exceptionOrNull()?.message)
                        }
                        true
                    } else {
                        false
                    }
                    val remainingCache = if (launchedFallback) {
                        ApkUpdateInstaller.getUpdateCacheSizeBytes(appContext)
                    } else {
                        val (cleanupReport, rem) = withContext(Dispatchers.IO) {
                            val rep = ApkUpdateInstaller.cleanupUpdateCacheWithReport(appContext)
                            rep to ApkUpdateInstaller.getUpdateCacheSizeBytes(appContext)
                        }
                        if (cleanupReport.deletedFiles.isNotEmpty()) {
                            appendLog(
                                LogLevel.INFO,
                                "Cleaned APK cache after install error (${ApkUpdateInstaller.formatCacheSizeBytes(cleanupReport.bytesFreed)})",
                                "Deleted: ${cleanupReport.deletedFiles.joinToString(", ")}",
                            )
                        }
                        rem
                    }
                    _uiState.update {
                        it.copy(
                            updateState = it.updateState.copy(
                                isInstallingApk = false,
                                downloadedApkPath = if (launchedFallback) apkFile.absolutePath else null,
                                updateCacheSizeBytes = remainingCache,
                                needsUnknownSourcesPermission = !stillCanInstall,
                                errorKind = UpdateErrorKind.INSTALL_FAILED,
                                lastErrorWasManual = true,
                                installFailureReport = report,
                                systemInstallerFallbackMessage = if (launchedFallback) {
                                    ApkUpdateInstaller.SYSTEM_INSTALLER_FALLBACK_MESSAGE
                                } else {
                                    null
                                },
                                statusMessage = if (launchedFallback) {
                                    ApkUpdateInstaller.SYSTEM_INSTALLER_FALLBACK_MESSAGE
                                } else {
                                    msg
                                },
                            ),
                        )
                    }
                },
            )
        }
    }

    private fun handlePackageInstallerCallback(event: PackageInstallerCallbackEvent) {
        val currentUpd = _uiState.value.updateState
        if (!currentUpd.isInstallingApk && event.sessionId != activeInstallSessionId) return

        when (event.status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = event.confirmIntent
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching {
                        appContext.startActivity(confirm)
                        _uiState.update { cur ->
                            cur.copy(
                                updateState = cur.updateState.copy(
                                    statusMessage = "Waiting for Android install confirmation...",
                                ),
                            )
                        }
                    }.onFailure { err ->
                        activeInstallSessionId = -1
                        ApkUpdateInstaller.cleanupUpdateCache(appContext)
                        val remainingCache = ApkUpdateInstaller.getUpdateCacheSizeBytes(appContext)
                        val msg = "Unable to launch system install prompt: ${err.message}"
                        val canInstall = ApkUpdateInstaller.canRequestPackageInstalls(appContext)
                        val report = ApkInstallDiagnostics.analyzeInstallFailure(
                            preCheck = currentUpd.preInstallVerification,
                            installerStatus = event.status,
                            installerStatusMessage = err.message,
                            canRequestPackageInstalls = canInstall,
                            fallbackErrorText = msg,
                        )
                        _uiState.update { cur ->
                            cur.copy(
                                updateState = cur.updateState.copy(
                                    isInstallingApk = false,
                                    downloadedApkPath = null,
                                    updateCacheSizeBytes = remainingCache,
                                    errorKind = UpdateErrorKind.INSTALL_FAILED,
                                    lastErrorWasManual = true,
                                    installFailureReport = report,
                                    statusMessage = msg,
                                ),
                            )
                        }
                    }
                }
            }

            PackageInstaller.STATUS_SUCCESS -> {
                activeInstallSessionId = -1
                ApkUpdateInstaller.cleanupUpdateCache(appContext)
                val remainingCache = ApkUpdateInstaller.getUpdateCacheSizeBytes(appContext)
                val rawLabel = currentUpd.cleanVersionLabel
                    ?: currentUpd.releaseTag
                    ?: BuildConfig.VERSION_NAME
                val cleanLabel = "v${rawLabel.removePrefix("v").removePrefix("V")}"
                GitHubRepoConfig.recordSuccessfulUpdateLabel(appContext, cleanLabel)
                appendLog(LogLevel.SUCCESS, "Updated to $cleanLabel")
                _uiState.update { cur ->
                    cur.copy(
                        latestFailureReport = if (cur.latestFailureReport?.failingItem?.startsWith("APK") == true) {
                            null
                        } else {
                            cur.latestFailureReport
                        },
                        updateState = cur.updateState.copy(
                            isInstallingApk = false,
                            updateAvailable = false,
                            downloadedApkPath = null,
                            updateCacheSizeBytes = remainingCache,
                            updatedToVersionLabel = cleanLabel,
                            errorKind = UpdateErrorKind.NONE,
                            lastErrorWasManual = false,
                            lastInstallerStatusCode = PackageInstaller.STATUS_SUCCESS,
                            lastInstallerStatusMessage = null,
                            installFailureReport = null,
                            systemInstallerFallbackMessage = null,
                            statusMessage = "Updated to $cleanLabel",
                        ),
                    )
                }
            }

            else -> {
                activeInstallSessionId = -1
                val canInstall = ApkUpdateInstaller.canRequestPackageInstalls(appContext)
                val apkFile = currentUpd.downloadedApkPath?.let { File(it) }?.takeIf { it.exists() }
                val preCheckPassed = currentUpd.preInstallVerification?.passed == true
                val useSystemInstallerFallback = preCheckPassed &&
                    ApkUpdateInstaller.shouldLaunchSystemInstallerFallback(
                        status = event.status,
                        statusMessage = event.statusMessage,
                        hasVerifiedApkFile = apkFile != null,
                    )
                if (useSystemInstallerFallback && apkFile != null) {
                    val fbRes = ApkUpdateInstaller.launchSystemInstaller(appContext, apkFile)
                    if (fbRes.isSuccess) {
                        appendLog(LogLevel.WARN, "In-app install blocked; opened system installer fallback")
                    } else {
                        appendLog(LogLevel.ERROR, "System installer fallback failed", fbRes.exceptionOrNull()?.message)
                    }
                } else {
                    ApkUpdateInstaller.cleanupUpdateCache(appContext)
                }
                val remainingCache = ApkUpdateInstaller.getUpdateCacheSizeBytes(appContext)
                val report = ApkInstallDiagnostics.analyzeInstallFailure(
                    preCheck = currentUpd.preInstallVerification,
                    installerStatus = event.status,
                    installerStatusMessage = event.statusMessage,
                    canRequestPackageInstalls = canInstall,
                )
                val statusName = ApkInstallDiagnostics.parsePackageInstallerStatusName(event.status)
                appendLog(
                    LogLevel.ERROR,
                    "APK install failed ($statusName)",
                    event.statusMessage ?: report.errorText,
                )
                _uiState.update { cur ->
                    cur.copy(
                        updateState = cur.updateState.copy(
                            isInstallingApk = false,
                            downloadedApkPath = if (useSystemInstallerFallback && apkFile != null) apkFile.absolutePath else null,
                            updateCacheSizeBytes = remainingCache,
                            needsUnknownSourcesPermission = !canInstall,
                            errorKind = if (!canInstall) {
                                UpdateErrorKind.INSTALLER_PERMISSION
                            } else {
                                UpdateErrorKind.INSTALL_FAILED
                            },
                            lastErrorWasManual = true,
                            lastInstallerStatusCode = event.status,
                            lastInstallerStatusMessage = event.statusMessage,
                            installFailureReport = report,
                            systemInstallerFallbackMessage = if (useSystemInstallerFallback) {
                                ApkUpdateInstaller.SYSTEM_INSTALLER_FALLBACK_MESSAGE
                            } else {
                                null
                            },
                            statusMessage = if (useSystemInstallerFallback) {
                                ApkUpdateInstaller.SYSTEM_INSTALLER_FALLBACK_MESSAGE
                            } else {
                                report.errorText
                            },
                        ),
                    )
                }
            }
        }
    }

    fun clearUpdateApkCache() {
        viewModelScope.launch {
            val (report, remaining) = withContext(Dispatchers.IO) {
                val rep = ApkUpdateInstaller.cleanupUpdateCacheWithReport(appContext)
                rep to ApkUpdateInstaller.getUpdateCacheSizeBytes(appContext)
            }
            _uiState.update { cur ->
                cur.copy(
                    updateState = cur.updateState.copy(
                        downloadedApkPath = null,
                        updateCacheSizeBytes = remaining,
                    ),
                )
            }
            val detail = if (report.deletedFiles.isNotEmpty()) {
                "Deleted: ${report.deletedFiles.joinToString(", ")}"
            } else {
                "No cached APK files found"
            }
            appendLog(
                LogLevel.INFO,
                "Cleared update APK cache (${ApkUpdateInstaller.formatCacheSizeBytes(report.bytesFreed)})",
                detail,
            )
        }
    }

    fun markUpdateDownloadOpened() {
        appendLog(
            LogLevel.INFO,
            "Opened GitHub release download link",
            _uiState.value.updateState.downloadUrl,
        )
    }

    // ==================== LOGS & HELPERS ====================

    fun clearLogs() {
        synchronized(logLock) {
            fullLogs.clear()
            compactLogProcessor.reset()
        }
        _uiState.update { it.copy(logs = emptyList()) }
        appendLog(LogLevel.INFO, "Log cleared")
    }

    fun buildPlainTextLogs(lastN: Int? = null): String {
        val logs = _uiState.value.logs
        if (logs.isEmpty()) return ""
        val selected = if (lastN == null || logs.size <= lastN) {
            logs
        } else {
            val tail = logs.takeLast(lastN)
            val first = logs.first()
            if (tail.first().id == first.id) tail else listOf(first) + tail
        }
        return selected.joinToString("\n") { formatLogEntry(it, includeDetail = true) }
    }

    fun buildFullDetailedTextLogs(): String {
        val snapshot = synchronized(logLock) { fullLogs.toList() }
        if (snapshot.isEmpty()) return ""
        return snapshot.joinToString("\n") { formatLogEntry(it, includeDetail = true) }
    }

    fun buildEssentialLogs(): String {
        val logs = _uiState.value.logs
        if (logs.isEmpty()) return ""

        val out = mutableListOf<String>()
        val header = logs.first()
        out += formatLogEntry(header, includeDetail = false)

        logs.lastOrNull {
            it.title.contains("mt7601u.bin", ignoreCase = true) && !it.detail.isNullOrBlank()
        }?.let { fwEntry ->
            if (fwEntry.id != header.id) {
                out += formatLogEntry(fwEntry, includeDetail = true)
            }
        }

        val runStartIdx = logs.indexOfLast {
            it.level == LogLevel.STEP && (
                it.title.startsWith("RUN ALL started") ||
                    it.title.startsWith("Step 11:") ||
                    it.title.startsWith("Step 10:") ||
                    it.title.startsWith("Step 9:") ||
                    it.title.startsWith("Step 8:") ||
                    it.title.startsWith("Step 7:") ||
                    it.title.startsWith("Step 6:") ||
                    it.title.startsWith("Step 5:") ||
                    it.title.startsWith("Step 4:") ||
                    it.title.startsWith("Step 3: Uploading firmware") ||
                    it.title.startsWith("Step 3 (DIAGNOSTIC") ||
                    it.title.startsWith("Step 3 (SPLIT TEST") ||
                    it.title.startsWith("Step 2.1:") ||
                    it.title.startsWith("Step 1:")
                )
        }.takeIf { it >= 0 } ?: 1.coerceAtMost(logs.lastIndex)

        logs.subList(0, runStartIdx).lastOrNull {
            it.title.startsWith("USB ATTACHED:") || it.title.startsWith("MT7601U 148F:7601 attached")
        }?.let { attachEntry ->
            if (attachEntry.id != header.id) {
                out += formatLogEntry(attachEntry, includeDetail = false)
            }
        }

        val relevant = logs.subList(runStartIdx, logs.size)
        for (entry in relevant) {
            out += formatLogEntry(entry, includeDetail = true)
        }

        return out.joinToString("\n")
    }

    fun buildCopySummaryLogs(): String {
        val snapshot = _uiState.value
        return StepLogFormatter.buildCopySummaryText(
            logs = snapshot.logs,
            runAllState = snapshot.runAllState,
            passiveScanResult = snapshot.mt7601uPassiveScanResult,
            activeScanResult = snapshot.mt7601uActiveScanResult,
            openAuthAssocResult = snapshot.mt7601uOpenAuthAssocResult,
            wpa2HandshakeResult = snapshot.mt7601uWpa2HandshakeResult,
            wpa2CompleteResult = snapshot.mt7601uWpa2CompleteResult,
            dhcpResult = snapshot.mt7601uDhcpResult,
            dhcpPingResult = snapshot.mt7601uDhcpPingResult,
            sessionResult = snapshot.mt7601uSessionResult,
            vpnResult = snapshot.mt7601uVpnResult,
            failureDiagnosticsReport = snapshot.latestFailureReport,
            lastExitNotice = snapshot.lastExitNotice,
            dongleMacState = snapshot.dongleMacState,
        )
    }

    fun dismissFailureReport() {
        _uiState.update { it.copy(latestFailureReport = null) }
    }

    fun dismissExitNotice() {
        AppExitTracker.dismissCurrentNotice()
        _uiState.update { it.copy(lastExitNotice = null) }
    }

    private fun updateActiveStage(stage: String) {
        currentActiveStage = stage
        AppExitTracker.setActiveStep(stage)
    }

    private fun startAnrWatchdog() {
        if (anrWatchdog != null) return
        anrWatchdog = AnrWatchdog(
            timeoutMs = 5_000L,
            pollIntervalMs = 2_000L,
            currentStepProvider = { currentActiveStage },
            onAnrDetected = { step, blockedMs, stack ->
                val msg = "Main thread blocked for ${blockedMs}ms during \"$step\""
                AppExitTracker.recordStuckStage(step, "$msg\n$stack")
                appendLog(LogLevel.WARN, "ANR Watchdog: $msg", stack)
            },
        ).also { it.start() }
    }

    private fun buildFailureDiagnosticReport(
        failingItem: String,
        errorText: String,
        domain: DiagnosticDomain = DiagnosticDomain.AUTO,
        httpStatusCode: Int? = null,
        rateLimitRemaining: Int? = null,
    ): FailureDiagnosticsReport {
        val st = _uiState.value
        val resolved = FailureDiagnosticsEngine.resolveDomain(
            FailureDiagnosticInput(failingItem = failingItem, errorText = errorText, domain = domain),
        )
        val includeWifiHardware = resolved == DiagnosticDomain.WIFI_STEP_OR_LINK
        val includeStage1Usb = includeWifiHardware || resolved == DiagnosticDomain.USB_STAGE1
        val telem = SpeedDebugController.telemetry.value
        val comReg0Hex = if (includeWifiHardware) {
            st.firmwareState.lastComReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) }
        } else null
        val macCtrlVal = if (includeWifiHardware) {
            st.mt7601uSessionResult?.macSysCtrlFinal
                ?: st.mt7601uRxdcCalResult?.macSysCtrlFinal
                ?: st.mt7601uCalResult?.macSysCtrlValue
                ?: st.mt7601uRfInitResult?.macSysCtrlValue
                ?: st.mt7601uBbpInitResult?.macSysCtrlValue
                ?: st.mt7601uMacInitResult?.macSysCtrlValue
        } else null
        val macCtrlHex = macCtrlVal?.let { Mt7601uProtocol.formatU32Hex(it) }
        val bbpR0ByteVal = if (includeWifiHardware) {
            st.runAllState.bbpR0Byte
                ?: st.mt7601uRxdcCalResult?.bbpVersionByte
                ?: st.mt7601uCalResult?.bbpVersionByte
                ?: st.mt7601uRfInitResult?.bbpVersionByte
                ?: st.mt7601uBbpInitResult?.bbpVersionByte
                ?: st.mt7601uBbpWcidResult?.bbpVersionByte
        } else null
        val bbpR0Hex = bbpR0ByteVal?.let { "0x%02X".format(Locale.US, it) }
        val rateCtlHex = if (includeWifiHardware) {
            st.sessionSnapshot.activeRateCtlHex ?: telem.activeRateCtlHex
        } else null
        return FailureDiagnosticsEngine.analyze(
            FailureDiagnosticInput(
                failingItem = failingItem,
                errorText = errorText,
                domain = resolved,
                comReg0Hex = comReg0Hex,
                macSysCtrlHex = macCtrlHex,
                bbpR0Hex = bbpR0Hex,
                rateCtlHex = rateCtlHex,
                rssiDbm = if (includeWifiHardware) st.sessionSnapshot.apRssiDbm else null,
                channel = if (includeWifiHardware) st.sessionSnapshot.channel else null,
                txRetries = if (includeWifiHardware) telem.txRetries else 0L,
                rxErrors = if (includeWifiHardware) telem.rxErrors else 0L,
                txQueueDrops = if (includeWifiHardware) telem.txQueueFullDrops else 0L,
                usbTxFailures = if (includeStage1Usb) telem.usbTxFailuresTotal else 0L,
                usbRxFailures = if (includeStage1Usb) telem.usbRxFailuresTotal else 0L,
                httpStatusCode = httpStatusCode,
                rateLimitRemaining = rateLimitRemaining,
                recentLogs = st.logs,
            ),
        )
    }

    private fun recordFailureDiagnostic(
        failingItem: String,
        errorText: String,
        domain: DiagnosticDomain = DiagnosticDomain.AUTO,
        httpStatusCode: Int? = null,
        rateLimitRemaining: Int? = null,
    ): FailureDiagnosticsReport {
        val report = buildFailureDiagnosticReport(
            failingItem = failingItem,
            errorText = errorText,
            domain = domain,
            httpStatusCode = httpStatusCode,
            rateLimitRemaining = rateLimitRemaining,
        )
        _uiState.update { it.copy(latestFailureReport = report) }
        return report
    }

    fun saveLogsToUri(uri: Uri, onComplete: (Boolean, String) -> Unit) {
        val content = buildFullDetailedTextLogs().ifBlank { buildPlainTextLogs() }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    appContext.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(content.toByteArray(Charsets.UTF_8))
                        stream.flush()
                    } ?: error("Unable to open output stream")
                }
            }
            result.fold(
                onSuccess = {
                    val kb = content.length / 1024.0
                    onComplete(true, "Saved full detailed log (${"%.1f".format(Locale.US, kb)} KB)")
                },
                onFailure = { err ->
                    onComplete(false, "Save failed: ${err.message ?: err::class.java.simpleName}")
                },
            )
        }
    }

    private fun formatLogEntry(entry: LogEntry, includeDetail: Boolean): String {
        val head = "[${entry.timestamp}] [${entry.level.name}] ${entry.title}"
        return if (!includeDetail || entry.detail.isNullOrBlank()) {
            head
        } else {
            "$head\n  ${entry.detail.replace("\n", "\n  ")}"
        }
    }

    private fun runSwitchWithPayloads(label: String, payloads: List<ByteArray>) {
        step1AwaitingSummary = true
        val manager = usbManager
        if (manager == null) {
            step1AwaitingSummary = false
            failSwitch("UsbManager unavailable", null)
            appendStepSummary(1, false, "UsbManager unavailable", "Target=148F:2878", "Aborted", "NO_USB_MANAGER")
            return
        }

        appendLog(LogLevel.STEP, "Step 1: Searching for target device 148F:2878...")
        val device = findTargetMassStorageUsbDevice()
        if (device == null) {
            val wifi = findTargetWifiUsbDevice()
            if (wifi != null) {
                step1AwaitingSummary = false
                appendLog(
                    LogLevel.SUCCESS,
                    "148F:7601 is already attached!",
                    "Device is already in WiFi mode (${wifi.deviceName}). Use Step 2/3 below.",
                )
                appendStepSummary(
                    step = 1,
                    passed = true,
                    keyLine2 = "Device=148F:7601 (already in WiFi mode)",
                    keyLine3 = "path=${wifi.deviceName}",
                    statusLine4 = "Ready for Step 2 / Step 3",
                    errorCode = "NONE",
                )
                _uiState.update {
                    it.copy(phase = SwitchPhase.SwitchedToWifi(wifi.toSummary(manager.hasPermission(wifi))))
                }
                return
            }
            step1AwaitingSummary = false
            failSwitch(
                message = "Target device 148F:2878 not found",
                detail = "Connected USB devices: ${manager.deviceList.size}. Attach 148F:2878 via OTG and tap Refresh.",
            )
            appendStepSummary(
                step = 1,
                passed = false,
                keyLine2 = "Target 148F:2878 not found (${manager.deviceList.size} USB dev)",
                keyLine3 = "Mode switch not sent",
                statusLine4 = "Action: Attach 148F:2878 via OTG",
                errorCode = "DEVICE_NOT_FOUND",
            )
            return
        }

        appendLog(
            LogLevel.INFO,
            "Found 148F:2878 at ${device.deviceName}",
            "Product=${device.productName ?: "N/A"}, Manufacturer=${device.manufacturerName ?: "N/A"}, Interfaces=${device.interfaceCount}",
        )

        if (!manager.hasPermission(device)) {
            appendLog(LogLevel.STEP, "Step 1b: Requesting USB Host permission for 148F:2878...")
            requestDevicePermission(device) {
                runSwitchWithPayloads(label, payloads)
            }
            return
        }

        appendLog(LogLevel.INFO, "USB permission already granted for 148F:2878")
        executeUsbTransferSequence(manager, device, label, payloads)
    }

    private fun requestDevicePermission(device: UsbDevice, onGranted: () -> Unit) {
        val manager = usbManager ?: return
        pendingActionAfterPermission = onGranted
        _uiState.update { it.copy(phase = SwitchPhase.RequestingPermission) }

        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val intent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(appContext.packageName)
        }
        val pendingIntent = PendingIntent.getBroadcast(appContext, 0, intent, flags)
        manager.requestPermission(device, pendingIntent)
    }

    private fun executeUsbTransferSequence(
        manager: UsbManager,
        device: UsbDevice,
        label: String,
        payloads: List<ByteArray>,
    ) {
        reenumerationTimeoutJob?.cancel()
        _uiState.update { it.copy(phase = SwitchPhase.Switching) }

        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                var connection: UsbDeviceConnection? = null
                var claimedInterface: UsbInterface? = null

                try {
                    if (device.interfaceCount == 0) {
                        failSwitch("Device reports 0 interfaces", null)
                        return@withContext
                    }

                    val intf0 = device.getInterface(0)
                    val classMatch = intf0.interfaceClass == UsbTargetConstants.MASS_STORAGE_CLASS &&
                        intf0.interfaceSubclass == UsbTargetConstants.MASS_STORAGE_SUBCLASS_SCSI &&
                        intf0.interfaceProtocol == UsbTargetConstants.MASS_STORAGE_PROTOCOL_BOT

                    appendLog(
                        if (classMatch) LogLevel.INFO else LogLevel.WARN,
                        "Interface 0: class=0x%02X sub=0x%02X proto=0x%02X (%s)".format(
                            intf0.interfaceClass,
                            intf0.interfaceSubclass,
                            intf0.interfaceProtocol,
                            if (classMatch) "Mass Storage BOT" else "Expected 08/06/50",
                        ),
                        "Endpoint count = ${intf0.endpointCount}",
                    )

                    val (epOut, epIn) = resolveEndpoints(intf0)
                    if (epOut == null || epIn == null) {
                        failSwitch(
                            message = "Required bulk endpoints missing on interface 0",
                            detail = "Found OUT=${epOut?.address?.let { "0x%02X".format(it) }}, IN=${epIn?.address?.let { "0x%02X".format(it) }}",
                        )
                        return@withContext
                    }

                    appendLog(LogLevel.STEP, "Step 2: Opening device and calling claimInterface(0, force=true)...")
                    connection = manager.openDevice(device)
                    if (connection == null) {
                        failSwitch(
                            message = "openDevice() returned null",
                            detail = "Permission may have been revoked or device disconnected.",
                        )
                        return@withContext
                    }
                    appendLog(LogLevel.INFO, "openDevice() succeeded (fd=${connection.fileDescriptor})")

                    val claimed = connection.claimInterface(intf0, true)
                    if (!claimed) {
                        failSwitch(
                            message = "claimInterface(interface 0, force=true) returned false",
                            detail = "Kernel usb-storage driver or another process could not be detached.",
                        )
                        return@withContext
                    }
                    claimedInterface = intf0
                    appendLog(LogLevel.SUCCESS, "claimInterface(interface 0, force=true) -> true")

                    appendLog(LogLevel.STEP, "Step 3: $label")

                    var allSucceeded = true
                    for ((index, payload) in payloads.withIndex()) {
                        val stepLabel = if (payloads.size > 1) "[${index + 1}/${payloads.size}] " else ""
                        val cbwDesc = ScsiBotProtocol.describeCbwIfValid(payload)
                        appendLog(
                            LogLevel.TX,
                            "${stepLabel}Bulk OUT ep 0x%02X (${payload.size} bytes)".format(epOut.address),
                            buildString {
                                if (cbwDesc != null) appendLine(cbwDesc)
                                append(ScsiBotProtocol.formatHex(payload))
                            },
                        )

                        val outResult = connection.bulkTransfer(
                            epOut,
                            payload,
                            payload.size,
                            UsbTargetConstants.USB_BULK_TIMEOUT_MS,
                        )
                        if (outResult < 0 || outResult != payload.size) {
                            allSucceeded = false
                            failSwitch(
                                message = "${stepLabel}bulkTransfer OUT failed (ret=$outResult, expected=${payload.size})",
                                detail = "Endpoint 0x%02X rejected transfer or timed out. Try a different message or BOT Reset.".format(epOut.address),
                                expandAlternate = true,
                            )
                            break
                        }
                        appendLog(
                            LogLevel.INFO,
                            "${stepLabel}Bulk OUT sent $outResult / ${payload.size} bytes OK",
                        )

                        val rxSize = epIn.maxPacketSize.coerceAtLeast(512)
                        val rxBuffer = ByteArray(rxSize)
                        val inResult = connection.bulkTransfer(
                            epIn,
                            rxBuffer,
                            rxBuffer.size,
                            UsbTargetConstants.USB_BULK_TIMEOUT_MS,
                        )

                        if (inResult < 0) {
                            allSucceeded = false
                            failSwitch(
                                message = "${stepLabel}bulkTransfer IN (CSW) failed on ep 0x%02X (ret=$inResult)".format(epIn.address),
                                detail = "Device did not return a 13-byte CSW within ${UsbTargetConstants.USB_BULK_TIMEOUT_MS}ms (may have stalled or immediately disconnected to re-enumerate).",
                                expandAlternate = true,
                            )
                            break
                        }

                        val rxSlice = rxBuffer.copyOfRange(0, inResult)
                        val csw = ScsiBotProtocol.parseCsw(rxBuffer, inResult)
                        if (csw != null) {
                            appendLog(
                                if (csw.isSuccess) LogLevel.RX else LogLevel.WARN,
                                "${stepLabel}CSW RX ($inResult bytes): ${csw.statusLabel}",
                                "Sig=0x%08X (%s), Tag=0x%08X, Residue=%d\nRaw: %s".format(
                                    csw.signature,
                                    if (csw.isSignatureValid) "valid USBS" else "INVALID sig!",
                                    csw.tag,
                                    csw.dataResidue,
                                    ScsiBotProtocol.formatHex(rxSlice),
                                ),
                            )
                            if (!csw.isSuccess) {
                                allSucceeded = false
                                failSwitch(
                                    message = "${stepLabel}SCSI command rejected: ${csw.statusLabel}",
                                    detail = "CSW raw: ${ScsiBotProtocol.formatHex(rxSlice)}. Try an alternate message below.",
                                    expandAlternate = true,
                                )
                                break
                            }
                        } else {
                            allSucceeded = false
                            appendLog(
                                LogLevel.WARN,
                                "${stepLabel}Bulk IN returned $inResult bytes (expected 13-byte CSW)",
                                "Raw: ${ScsiBotProtocol.formatHex(rxSlice)}",
                            )
                            failSwitch(
                                message = "${stepLabel}Malformed or short CSW ($inResult bytes)",
                                detail = "Raw RX: ${ScsiBotProtocol.formatHex(rxSlice)}. Try a different message.",
                                expandAlternate = true,
                            )
                            break
                        }

                        if (index < payloads.lastIndex) {
                            delay(150)
                        }
                    }

                    if (allSucceeded) {
                        appendLog(
                            LogLevel.SUCCESS,
                            "SCSI BOT sequence completed with CSW 0x00!",
                            "Waiting for USB detach (148F:2878) and re-enumeration as 148F:7601...",
                        )
                        startReenumerationWatcher()
                    }
                } catch (e: Exception) {
                    failSwitch(
                        message = "USB transfer exception: ${e.message ?: e::class.java.simpleName}",
                        detail = e.stackTraceToString().take(400),
                        expandAlternate = true,
                    )
                } finally {
                    if (connection != null && claimedInterface != null) {
                        val released = runCatching { connection.releaseInterface(claimedInterface) }.getOrNull()
                        appendLog(LogLevel.INFO, "releaseInterface(0) -> $released")
                    }
                    if (connection != null) {
                        runCatching { connection.close() }
                        appendLog(LogLevel.INFO, "UsbDeviceConnection closed")
                    }
                }
            }
        }
    }

    private fun resolveEndpoints(intf: UsbInterface): Pair<UsbEndpoint?, UsbEndpoint?> {
        var exactOut: UsbEndpoint? = null
        var exactIn: UsbEndpoint? = null
        var fallbackOut: UsbEndpoint? = null
        var fallbackIn: UsbEndpoint? = null

        for (i in 0 until intf.endpointCount) {
            val ep = intf.getEndpoint(i)
            val dirName = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
            val typeName = when (ep.type) {
                UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                UsbConstants.USB_ENDPOINT_XFER_INT -> "INT"
                UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOC"
                else -> "CTRL"
            }
            appendLog(
                LogLevel.INFO,
                "Endpoint[$i]: addr=0x%02X dir=$dirName type=$typeName maxPkt=${ep.maxPacketSize}".format(ep.address),
            )

            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_OUT) {
                    if (ep.address == UsbTargetConstants.EXPECTED_EP_OUT_ADDR) exactOut = ep
                    if (fallbackOut == null) fallbackOut = ep
                } else if (ep.direction == UsbConstants.USB_DIR_IN) {
                    if (ep.address == UsbTargetConstants.EXPECTED_EP_IN_ADDR) exactIn = ep
                    if (fallbackIn == null) fallbackIn = ep
                }
            }
        }

        val chosenOut = exactOut ?: fallbackOut
        val chosenIn = exactIn ?: fallbackIn

        if (chosenOut != null && chosenOut.address != UsbTargetConstants.EXPECTED_EP_OUT_ADDR) {
            appendLog(
                LogLevel.WARN,
                "Expected bulk OUT 0x08, using 0x%02X instead".format(chosenOut.address),
            )
        }
        if (chosenIn != null && chosenIn.address != UsbTargetConstants.EXPECTED_EP_IN_ADDR) {
            appendLog(
                LogLevel.WARN,
                "Expected bulk IN 0x84, using 0x%02X instead".format(chosenIn.address),
            )
        }

        return chosenOut to chosenIn
    }

    private fun startReenumerationWatcher() {
        reenumerationTimeoutJob?.cancel()
        val wifiNow = findTargetWifiUsbDevice()
        if (wifiNow != null) {
            val summary = wifiNow.toSummary(usbManager?.hasPermission(wifiNow) == true)
            appendLog(LogLevel.SUCCESS, "148F:7601 already enumerated!", summary.deviceName)
            if (step1AwaitingSummary) {
                step1AwaitingSummary = false
                appendStepSummary(
                    step = 1,
                    passed = true,
                    keyLine2 = "Device=${summary.vidPidHex()} (already enumerated)",
                    keyLine3 = "CSW=0x00 | re-enumeration OK",
                    statusLine4 = "path=${summary.deviceName}",
                    errorCode = "NONE",
                )
            }
            _uiState.update { it.copy(phase = SwitchPhase.SwitchedToWifi(summary)) }
            return
        }

        _uiState.update { it.copy(phase = SwitchPhase.AwaitingReenumeration) }
        reenumerationTimeoutJob = viewModelScope.launch {
            delay(UsbTargetConstants.REENUMERATION_WAIT_MS)
            refreshDevices(silent = true)
            val state = _uiState.value
            if (state.phase is SwitchPhase.AwaitingReenumeration) {
                if (state.targetWifiDevice != null) {
                    if (step1AwaitingSummary) {
                        step1AwaitingSummary = false
                        appendStepSummary(
                            step = 1,
                            passed = true,
                            keyLine2 = "Device=${state.targetWifiDevice.vidPidHex()}",
                            keyLine3 = "Re-enumeration detected on rescan",
                            statusLine4 = "path=${state.targetWifiDevice.deviceName}",
                            errorCode = "NONE",
                        )
                    }
                    _uiState.update { it.copy(phase = SwitchPhase.SwitchedToWifi(state.targetWifiDevice)) }
                } else {
                    val stillMassStorage = state.targetMassStorageDevice != null
                    val msg = if (stillMassStorage) {
                        "148F:2878 did not re-enumerate to 148F:7601 within 12s"
                    } else {
                        "Timed out waiting for 148F:7601 attach event (12s)"
                    }
                    appendLog(
                        LogLevel.WARN,
                        msg,
                        "Try a different switch message or tap Refresh to re-scan USB devices.",
                    )
                    if (step1AwaitingSummary) {
                        step1AwaitingSummary = false
                        appendStepSummary(
                            step = 1,
                            passed = false,
                            keyLine2 = msg,
                            keyLine3 = "stillMassStorage=$stillMassStorage",
                            statusLine4 = "Action: Try alternate switch message or Refresh",
                            errorCode = "REENUM_TIMEOUT_12S",
                        )
                    }
                    _uiState.update {
                        it.copy(
                            showAlternateComposer = true,
                            phase = SwitchPhase.Failed(
                                message = msg,
                                detail = "You can pick an alternate SCSI/BOT message below or tap Refresh.",
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun failSwitch(
        message: String,
        detail: String?,
        expandAlternate: Boolean = false,
    ) {
        appendLog(LogLevel.ERROR, message, detail)
        if (step1AwaitingSummary && (_uiState.value.phase is SwitchPhase.Switching || _uiState.value.phase is SwitchPhase.RequestingPermission)) {
            step1AwaitingSummary = false
            appendStepSummary(
                step = 1,
                passed = false,
                keyLine2 = message,
                keyLine3 = detail ?: "USB switch failed",
                statusLine4 = "Aborted",
                errorCode = message,
            )
        }
        recordFailureDiagnostic(
            failingItem = message,
            errorText = listOfNotNull(message, detail).joinToString(" — "),
        )
        _uiState.update {
            it.copy(
                showAlternateComposer = it.showAlternateComposer || expandAlternate,
                phase = SwitchPhase.Failed(message = message, detail = detail),
            )
        }
    }

    private fun findTargetMassStorageUsbDevice(): UsbDevice? =
        usbManager?.deviceList?.values?.firstOrNull {
            it.vendorId == UsbTargetConstants.TARGET_VID &&
                it.productId == UsbTargetConstants.TARGET_MASS_STORAGE_PID
        }

    private fun findTargetWifiUsbDevice(): UsbDevice? =
        usbManager?.deviceList?.values?.firstOrNull {
            it.vendorId == UsbTargetConstants.TARGET_VID &&
                it.productId == UsbTargetConstants.TARGET_WIFI_PID
        }

    private fun appendLog(level: LogLevel, title: String, detail: String? = null) {
        val compacted = mutableListOf<LogEntry>()
        synchronized(logLock) {
            val ts = timeFormatter.format(Date())
            val fullEntry = LogEntry(
                id = logIdGen.incrementAndGet(),
                timestamp = ts,
                level = level,
                title = title,
                detail = detail,
            )
            fullLogs.add(fullEntry)
            if (fullLogs.size > MAX_FULL_LOG_ENTRIES) {
                fullLogs.removeAt(0)
            }
            compactLogProcessor.process(level, title, detail) { cLevel, cTitle, cDetail ->
                compacted += LogEntry(
                    id = logIdGen.incrementAndGet(),
                    timestamp = ts,
                    level = cLevel,
                    title = cTitle,
                    detail = cDetail,
                )
            }
        }
        if (compacted.isNotEmpty()) {
            _uiState.update { current ->
                current.copy(logs = (current.logs + compacted).takeLast(MAX_LOG_ENTRIES))
            }
        }
    }

    private fun recordStepSummaryIfPresent(title: String, detail: String?) {
        val match = stepSummaryTitleRegex.find(title) ?: return
        val rawStep = match.groupValues[1]
        val stepNum = when (rawStep) {
            "15c" -> 16
            "16a" -> 17
            "16b+16c" -> 18
            "17a" -> 19
            else -> rawStep.toIntOrNull() ?: return
        }
        latestStepSummaries[stepNum] = if (detail.isNullOrBlank()) title else "$title\n$detail"
    }

    private fun appendCompactDirect(level: LogLevel, title: String, detail: String? = null) {
        val entry = synchronized(logLock) {
            recordStepSummaryIfPresent(title, detail)
            LogEntry(
                id = logIdGen.incrementAndGet(),
                timestamp = timeFormatter.format(Date()),
                level = level,
                title = title,
                detail = detail,
            )
        }
        _uiState.update { current ->
            current.copy(logs = (current.logs + entry).takeLast(MAX_LOG_ENTRIES))
        }
    }

    private fun appendFullOnly(level: LogLevel, title: String, detail: String? = null) {
        synchronized(logLock) {
            fullLogs.add(
                LogEntry(
                    id = logIdGen.incrementAndGet(),
                    timestamp = timeFormatter.format(Date()),
                    level = level,
                    title = title,
                    detail = detail,
                ),
            )
            if (fullLogs.size > MAX_FULL_LOG_ENTRIES) {
                fullLogs.removeAt(0)
            }
        }
    }

    private fun appendBothDirect(level: LogLevel, title: String, detail: String? = null) {
        val flushed = mutableListOf<LogEntry>()
        val ts = timeFormatter.format(Date())
        synchronized(logLock) {
            recordStepSummaryIfPresent(title, detail)
            compactLogProcessor.flush { cLevel, cTitle, cDetail ->
                flushed += LogEntry(
                    id = logIdGen.incrementAndGet(),
                    timestamp = ts,
                    level = cLevel,
                    title = cTitle,
                    detail = cDetail,
                )
            }
            fullLogs.add(
                LogEntry(
                    id = logIdGen.incrementAndGet(),
                    timestamp = ts,
                    level = level,
                    title = title,
                    detail = detail,
                ),
            )
            if (fullLogs.size > MAX_FULL_LOG_ENTRIES) {
                fullLogs.removeAt(0)
            }
            flushed += LogEntry(
                id = logIdGen.incrementAndGet(),
                timestamp = ts,
                level = level,
                title = title,
                detail = detail,
            )
        }
        _uiState.update { current ->
            current.copy(logs = (current.logs + flushed).takeLast(MAX_LOG_ENTRIES))
        }
    }

    // ==================== RUN ALL (STEPS 1-14 ORCHESTRATOR) ====================

    fun runAllSteps() {
        val current = _uiState.value
        if (current.sessionSnapshot.state != SessionConnectionState.IDLE ||
            current.runAllState.isRunning ||
            current.isRunningDhcpPing ||
            current.isRunningDhcpDiscover ||
            current.isRunningWpa2Complete ||
            current.isRunningWpa2Handshake ||
            current.isRunningOpenAuthAssoc ||
            current.isRunningActiveScan ||
            current.isRunningPassiveScan ||
            current.isRunningRxdcCal ||
            current.isCalibrating ||
            current.isInitializingRf ||
            current.isInitializingBbp ||
            current.isCheckingBbpWcid ||
            current.isInitializingMac ||
            current.isTestingMcu ||
            current.isReadingEeprom ||
            current.firmwareState.isUploading ||
            current.firmwareState.isDownloading
        ) {
            appendLog(LogLevel.WARN, "Another USB or firmware operation is already running.")
            return
        }

        val preflightCache = current.firmwareState.cachedFirmware
            ?: Mt7601uFirmwareStorage.loadBundledOrCachedFirmware(appContext).getOrNull()?.also { loaded ->
                _uiState.update {
                    it.copy(
                        firmwareState = it.firmwareState.copy(
                            cachedFirmware = loaded,
                            isBundled = loaded.sourceLabel.contains("Bundled", ignoreCase = true),
                            statusNote = "Ready: ${loaded.sourceLabel} (${loaded.image.totalSize} B)",
                        ),
                    )
                }
            }

        if (preflightCache == null) {
            val missingMsg =
                "Firmware not cached. Disconnect dongle, connect internet, tap Download firmware."
            appendBothDirect(
                LogLevel.ERROR,
                missingMsg,
                "RUN ALL is offline-only and needs files/firmware/mt7601u.bin cached first.",
            )
            failSwitch(
                message = missingMsg,
                detail = "Tap Download firmware (online) or Import firmware from file (offline).",
            )
            _uiState.update {
                it.copy(
                    runAllState = RunAllState(
                        isRunning = false,
                        currentStep = null,
                        stepStatuses = List(14) { StepRunStatus.PENDING },
                        failedStep = 0,
                        failedStepName = "Firmware not cached",
                        failedSummary5Lines = missingMsg,
                        completed = true,
                        allPassed = false,
                    ),
                )
            }
            return
        }

        synchronized(logLock) {
            latestStepSummaries.clear()
        }

        // Known-good defaults enforced automatically for RUN ALL
        _uiState.update {
            it.copy(
                firmwareState = it.firmwareState.copy(
                    skipVendorReset = FirmwareLoaderKnownGood.DEFAULT_SKIP_VENDOR_RESET,
                    chunkPayloadBytes = FirmwareLoaderKnownGood.DEFAULT_CHUNK_PAYLOAD_BYTES,
                    useUsbRequestUrb = FirmwareLoaderKnownGood.DEFAULT_USE_USB_REQUEST_URB,
                ),
                rxdcCalRestoreFailed = false,
                passiveScanRestoreFailed = false,
                activeScanRestoreFailed = false,
                openAuthAssocRestoreFailed = false,
                wpa2HandshakeRestoreFailed = false,
                wpa2CompleteRestoreFailed = false,
                dhcpRestoreFailed = false,
                dhcpPingRestoreFailed = false,
                runAllState = RunAllState(
                    isRunning = true,
                    currentStep = 1,
                    stepStatuses = List(14) { StepRunStatus.PENDING },
                    step15bStatus = if (_uiState.value.wpa2Passphrase.isNotEmpty()) StepRunStatus.PENDING else null,
                    step15cStatus = if (_uiState.value.wpa2Passphrase.isNotEmpty()) StepRunStatus.PENDING else null,
                    step16aStatus = if (_uiState.value.wpa2Passphrase.isNotEmpty()) StepRunStatus.PENDING else null,
                    step16bcStatus = if (_uiState.value.wpa2Passphrase.isNotEmpty()) StepRunStatus.PENDING else null,
                ),
            )
        }

        appendBothDirect(
            LogLevel.STEP,
            "RUN ALL started (offline): Steps 1-14 (skip_vendor_reset=ON, chunk=4096B)",
            "Using cached mt7601u.bin (${preflightCache.image.totalSize} B) | Auto-handles 148F:2878 -> 148F:7601.",
        )

        viewModelScope.launch {
            fun updateStepStatus(step: Int, status: StepRunStatus) {
                _uiState.update { st ->
                    val list = st.runAllState.stepStatuses.toMutableList()
                    if (step in 1..list.size) {
                        list[step - 1] = status
                    }
                    val updated15b = if (step == 15) status else st.runAllState.step15bStatus
                    val updated15c = if (step == 16) status else st.runAllState.step15cStatus
                    val updated16a = if (step == 17) status else st.runAllState.step16aStatus
                    val updated16bc = if (step == 18) status else st.runAllState.step16bcStatus
                    st.copy(
                        runAllState = st.runAllState.copy(
                            currentStep = if (status == StepRunStatus.RUNNING) step else st.runAllState.currentStep,
                            stepStatuses = list,
                            step15bStatus = updated15b,
                            step15cStatus = updated15c,
                            step16aStatus = updated16a,
                            step16bcStatus = updated16bc,
                        ),
                    )
                }
            }

            fun markStepPassed(
                step: Int,
                macAddress: String? = null,
                bbpR0Byte: Int? = null,
                bbpModeUsed: String? = null,
                bbpRegsWritten: Int? = null,
                bbpMismatchesCount: Int? = null,
            ) {
                _uiState.update { st ->
                    val list = st.runAllState.stepStatuses.toMutableList()
                    if (step in 1..list.size) {
                        list[step - 1] = StepRunStatus.PASS
                    }
                    val updated15b = if (step == 15) StepRunStatus.PASS else st.runAllState.step15bStatus
                    val updated15c = if (step == 16) StepRunStatus.PASS else st.runAllState.step15cStatus
                    val updated16a = if (step == 17) StepRunStatus.PASS else st.runAllState.step16aStatus
                    val updated16bc = if (step == 18) StepRunStatus.PASS else st.runAllState.step16bcStatus
                    st.copy(
                        runAllState = st.runAllState.copy(
                            stepStatuses = list,
                            step15bStatus = updated15b,
                            step15cStatus = updated15c,
                            step16aStatus = updated16a,
                            step16bcStatus = updated16bc,
                            macAddress = macAddress ?: st.runAllState.macAddress,
                            bbpR0Byte = bbpR0Byte ?: st.runAllState.bbpR0Byte,
                            bbpModeUsed = bbpModeUsed ?: st.runAllState.bbpModeUsed,
                            bbpRegsWritten = bbpRegsWritten ?: st.runAllState.bbpRegsWritten,
                            bbpMismatchesCount = bbpMismatchesCount ?: st.runAllState.bbpMismatchesCount,
                        ),
                    )
                }
            }

            fun failRunAll(step: Int, stepName: String, fallbackError: String) {
                val summary5 = synchronized(logLock) { latestStepSummaries[step] }
                    ?: StepLogFormatter.formatFiveLineStepSummary(
                        step = step,
                        passed = false,
                        keyLine2 = stepName,
                        keyLine3 = fallbackError,
                        statusLine4 = "RUN ALL stopped at Step $step",
                        errorCode = fallbackError,
                    ).let { (t, d) -> "$t\n$d" }

                _uiState.update { st ->
                    val list = st.runAllState.stepStatuses.toMutableList()
                    if (step in 1..list.size) {
                        list[step - 1] = StepRunStatus.FAIL
                        for (idx in step until list.size) {
                            list[idx] = StepRunStatus.SKIPPED
                        }
                    }
                    val updated15b = when {
                        step == 15 -> StepRunStatus.FAIL
                        step < 15 && st.runAllState.step15bStatus != null -> StepRunStatus.SKIPPED
                        else -> st.runAllState.step15bStatus
                    }
                    val updated15c = when {
                        step == 16 -> StepRunStatus.FAIL
                        step < 16 && st.runAllState.step15cStatus != null -> StepRunStatus.SKIPPED
                        else -> st.runAllState.step15cStatus
                    }
                    val updated16a = when {
                        step == 17 -> StepRunStatus.FAIL
                        step < 17 && st.runAllState.step16aStatus != null -> StepRunStatus.SKIPPED
                        else -> st.runAllState.step16aStatus
                    }
                    val updated16bc = when {
                        step == 18 -> StepRunStatus.FAIL
                        st.runAllState.step16bcStatus != null -> StepRunStatus.SKIPPED
                        else -> null
                    }
                    st.copy(
                        isReadingEeprom = false,
                        isTestingMcu = false,
                        isInitializingMac = false,
                        isCheckingBbpWcid = false,
                        isInitializingBbp = false,
                        isInitializingRf = false,
                        isCalibrating = false,
                        isRunningRxdcCal = false,
                        isRunningPassiveScan = false,
                        isRunningActiveScan = false,
                        isRunningOpenAuthAssoc = false,
                        isRunningWpa2Handshake = false,
                        isRunningWpa2Complete = false,
                        isRunningDhcpDiscover = false,
                        isRunningDhcpPing = false,
                        firmwareState = st.firmwareState.copy(
                            isDownloading = false,
                            isUploading = false,
                        ),
                        runAllState = st.runAllState.copy(
                            isRunning = false,
                            currentStep = step,
                            stepStatuses = list,
                            step15bStatus = updated15b,
                            step15cStatus = updated15c,
                            step16aStatus = updated16a,
                            step16bcStatus = updated16bc,
                            failedStep = step,
                            failedStepName = stepName,
                            failedSummary5Lines = summary5,
                            completed = true,
                            allPassed = false,
                        ),
                    )
                }
                appendBothDirect(
                    LogLevel.ERROR,
                    "RUN ALL STOPPED at Step $step ($stepName)",
                    summary5,
                )
                recordFailureDiagnostic(
                    failingItem = "Step $step ($stepName)",
                    errorText = "$fallbackError\n$summary5",
                )
            }

            val manager = usbManager
            if (manager == null) {
                failSwitch("UsbManager unavailable", null)
                appendStepSummary(1, false, "UsbManager unavailable", "Target=148F:2878", "Aborted", "NO_USB_MANAGER")
                failRunAll(1, "Mode Switch (148F:2878 -> 148F:7601)", "NO_USB_MANAGER")
                return@launch
            }

            // ---------- STEP 1: MODE SWITCH & RE-ENUMERATION ----------
            updateStepStatus(1, StepRunStatus.RUNNING)
            step1AwaitingSummary = false
            reenumerationTimeoutJob?.cancel()

            var wifiDevice = findTargetWifiUsbDevice()
            if (wifiDevice != null) {
                appendLog(
                    LogLevel.SUCCESS,
                    "Step 1: 148F:7601 already attached (${wifiDevice.deviceName})",
                    "Skipping SCSI eject and verifying USB permission.",
                )
                if (!ensureDevicePermission(manager, wifiDevice, "148F:7601")) {
                    appendStepSummary(
                        step = 1,
                        passed = false,
                        keyLine2 = "Device=148F:7601 attached, USB permission denied",
                        keyLine3 = "path=${wifiDevice.deviceName}",
                        statusLine4 = "Grant USB Host permission for 148F:7601",
                        errorCode = "USB_PERMISSION_DENIED",
                    )
                    failRunAll(1, "Mode Switch (148F:2878 -> 148F:7601)", "USB_PERMISSION_DENIED")
                    return@launch
                }
                val wifiSummary = wifiDevice.toSummary(true)
                appendStepSummary(
                    step = 1,
                    passed = true,
                    keyLine2 = "Device=${wifiSummary.vidPidHex()} (already in WiFi mode)",
                    keyLine3 = "path=${wifiSummary.deviceName}",
                    statusLine4 = "perm=true | Ready for Step 2",
                    errorCode = "NONE",
                )
                _uiState.update { it.copy(phase = SwitchPhase.SwitchedToWifi(wifiSummary)) }
                markStepPassed(1)
            } else {
                appendLog(LogLevel.STEP, "Step 1: Searching for target device 148F:2878...")
                val massDev = findTargetMassStorageUsbDevice()
                if (massDev == null) {
                    val detail = "Connected USB devices: ${manager.deviceList.size}. Attach 148F:2878 via OTG and retry."
                    failSwitch("Target device 148F:2878 not found", detail)
                    appendStepSummary(
                        step = 1,
                        passed = false,
                        keyLine2 = "Target 148F:2878 not found (${manager.deviceList.size} USB dev)",
                        keyLine3 = "Mode switch not sent",
                        statusLine4 = "Action: Attach 148F:2878 via OTG",
                        errorCode = "DEVICE_NOT_FOUND",
                    )
                    failRunAll(1, "Mode Switch (148F:2878 -> 148F:7601)", "DEVICE_NOT_FOUND")
                    return@launch
                }

                if (!ensureDevicePermission(manager, massDev, "148F:2878")) {
                    appendStepSummary(
                        step = 1,
                        passed = false,
                        keyLine2 = "USB permission denied for 148F:2878",
                        keyLine3 = "Mode switch not sent",
                        statusLine4 = "Grant USB Host permission when prompted",
                        errorCode = "USB_PERMISSION_DENIED",
                    )
                    failRunAll(1, "Mode Switch (148F:2878 -> 148F:7601)", "USB_PERMISSION_DENIED")
                    return@launch
                }

                val standardCbw = ScsiBotProtocol.buildScsiStartStopCbw(
                    tag = 0x00000001,
                    immed = false,
                    loEj = true,
                    start = false,
                )
                val (switchOk, switchErr) = sendScsiBotSwitchAndCheckCsw(manager, massDev, standardCbw)
                if (!switchOk) {
                    failSwitch("Step 1 SCSI mode switch failed", switchErr, expandAlternate = true)
                    appendStepSummary(
                        step = 1,
                        passed = false,
                        keyLine2 = "SCSI mode switch failed",
                        keyLine3 = switchErr,
                        statusLine4 = "Aborted before re-enumeration",
                        errorCode = switchErr,
                    )
                    failRunAll(1, "Mode Switch (148F:2878 -> 148F:7601)", switchErr)
                    return@launch
                }

                _uiState.update { it.copy(phase = SwitchPhase.AwaitingReenumeration) }
                appendLog(
                    LogLevel.STEP,
                    "Step 1: Waiting up to ${UsbTargetConstants.REENUMERATION_WAIT_MS / 1000}s for 148F:7601 re-enumeration...",
                )
                val deadline = System.currentTimeMillis() + UsbTargetConstants.REENUMERATION_WAIT_MS
                while (System.currentTimeMillis() < deadline) {
                    wifiDevice = findTargetWifiUsbDevice()
                    if (wifiDevice != null) break
                    delay(250L)
                }
                refreshDevices(silent = true)

                val foundWifi = wifiDevice
                if (foundWifi == null) {
                    val stillMass = findTargetMassStorageUsbDevice() != null
                    val msg = if (stillMass) {
                        "148F:2878 did not re-enumerate to 148F:7601 within 12s"
                    } else {
                        "Timed out waiting for 148F:7601 attach event (12s)"
                    }
                    failSwitch(msg, "Re-enumeration timeout after SCSI eject.", expandAlternate = true)
                    appendStepSummary(
                        step = 1,
                        passed = false,
                        keyLine2 = msg,
                        keyLine3 = "stillMassStorage=$stillMass",
                        statusLine4 = "Action: Try alternate switch message or Refresh",
                        errorCode = "REENUM_TIMEOUT_12S",
                    )
                    failRunAll(1, "Mode Switch (148F:2878 -> 148F:7601)", "REENUM_TIMEOUT_12S")
                    return@launch
                }

                if (!ensureDevicePermission(manager, foundWifi, "148F:7601")) {
                    appendStepSummary(
                        step = 1,
                        passed = false,
                        keyLine2 = "Device=148F:7601 attached, permission denied",
                        keyLine3 = "path=${foundWifi.deviceName}",
                        statusLine4 = "Grant USB Host permission for 148F:7601",
                        errorCode = "USB_PERMISSION_DENIED_WIFI",
                    )
                    failRunAll(1, "Mode Switch (148F:2878 -> 148F:7601)", "USB_PERMISSION_DENIED_WIFI")
                    return@launch
                }

                wifiDevice = foundWifi
                val wifiSummary = foundWifi.toSummary(true)
                appendStepSummary(
                    step = 1,
                    passed = true,
                    keyLine2 = "Device=${wifiSummary.vidPidHex()} (${wifiSummary.productName ?: "MT7601U"})",
                    keyLine3 = "CSW=0x00 | re-enumeration OK",
                    statusLine4 = "path=${wifiSummary.deviceName} | perm=true",
                    errorCode = "NONE",
                )
                _uiState.update { it.copy(phase = SwitchPhase.SwitchedToWifi(wifiSummary)) }
                markStepPassed(1)
            }

            // ---------- STEP 2: INSPECT REGISTERS ----------
            updateStepStatus(2, StepRunStatus.RUNNING)
            val devStep2 = findTargetWifiUsbDevice() ?: wifiDevice
            if (devStep2 == null) {
                failSwitch("MT7601U (148F:7601) detached before Step 2", null)
                appendStepSummary(2, false, "148F:7601 not found", "ASIC=N/A | MAC_CSR0=N/A", "Action: Re-attach device", "DEVICE_NOT_FOUND")
                failRunAll(2, "Inspect MT7601U Registers", "DEVICE_NOT_FOUND")
                return@launch
            }
            if (!ensureDevicePermission(manager, devStep2, "148F:7601")) {
                appendStepSummary(2, false, "USB permission denied for 148F:7601", "ASIC=N/A | MAC_CSR0=N/A", "Grant USB Host permission", "USB_PERMISSION_DENIED")
                failRunAll(2, "Inspect MT7601U Registers", "USB_PERMISSION_DENIED")
                return@launch
            }
            if (!executeMt7601uProbeInternal(manager, devStep2)) {
                failRunAll(2, "Inspect MT7601U Registers", "Register probe failed")
                return@launch
            }
            markStepPassed(2)

            // ---------- STEP 3: FIRMWARE CACHE/DOWNLOAD + UPLOAD ----------
            updateStepStatus(3, StepRunStatus.RUNNING)
            val devStep3 = findTargetWifiUsbDevice()
            if (devStep3 == null) {
                failSwitch("MT7601U (148F:7601) not attached before Step 3", null)
                appendStepSummary(3, false, "Device 148F:7601 not attached", "COM_REG0=N/A | chunks=0", "Action: Re-attach 148F:7601", "DEVICE_NOT_FOUND")
                failRunAll(3, "Upload Firmware (mt7601u.bin)", "DEVICE_NOT_FOUND")
                return@launch
            }
            if (!ensureDevicePermission(manager, devStep3, "148F:7601")) {
                appendStepSummary(3, false, "USB permission denied for 148F:7601", "COM_REG0=N/A", "Grant USB Host permission", "USB_PERMISSION_DENIED")
                failRunAll(3, "Upload Firmware (mt7601u.bin)", "USB_PERMISSION_DENIED")
                return@launch
            }

            val cached = _uiState.value.firmwareState.cachedFirmware
                ?: Mt7601uFirmwareStorage.loadBundledOrCachedFirmware(appContext).getOrNull()?.also { loaded ->
                    _uiState.update {
                        it.copy(
                            firmwareState = it.firmwareState.copy(
                                cachedFirmware = loaded,
                                isBundled = loaded.sourceLabel.contains("Bundled", ignoreCase = true),
                                statusNote = "Ready: ${loaded.sourceLabel} (${loaded.image.totalSize} B)",
                            ),
                        )
                    }
                }

            val step3Probe = Mt7601uUsbRecoveryHelper.probeAdapterState(manager, devStep3, ::appendLog)
            if (step3Probe.firmwareRunning) {
                appendLog(
                    LogLevel.INFO,
                    "Step 3: Firmware already running (MT_MCU_COM_REG0=0x00000001) — skipping firmware upload",
                    null,
                )
                val fwSummaryDev = devStep3.toSummary(true)
                _uiState.update {
                    it.copy(
                        firmwareState = it.firmwareState.copy(
                            isUploading = false,
                            firmwareRunning = true,
                            lastComReg0Value = 1,
                            statusNote = "Firmware already running (COM_REG0=0x00000001)",
                        ),
                        phase = SwitchPhase.FirmwareLoaded(
                            device = fwSummaryDev,
                            running = true,
                            comReg0Value = 1,
                        ),
                    )
                }
                appendStepSummary(
                    step = 3,
                    passed = true,
                    keyLine2 = "COM_REG0=0x00000001 | firmware already running",
                    keyLine3 = "Skipped re-upload on 148F:7601",
                    statusLine4 = "Detected via MT_MCU_COM_REG0 probe",
                    errorCode = "NONE",
                )
                markStepPassed(3)
            } else {
                if (cached == null) {
                    val missingMsg =
                        "Firmware not cached. Disconnect dongle, connect internet, tap Download firmware."
                    failSwitch(missingMsg, "RUN ALL never uses internet; cache mt7601u.bin first.")
                    appendStepSummary(
                        step = 3,
                        passed = false,
                        keyLine2 = missingMsg,
                        keyLine3 = "COM_REG0=N/A | chunks=0",
                        statusLine4 = "Offline cache missing",
                        errorCode = "FW_NOT_CACHED",
                    )
                    failRunAll(3, "Upload Firmware (mt7601u.bin)", missingMsg)
                    return@launch
                }
                appendLog(
                    LogLevel.INFO,
                    "Step 3: Using offline cached mt7601u.bin (${cached.image.totalSize} bytes)",
                    formatFirmwareSummary(cached),
                )

                val fwSummaryDev = devStep3.toSummary(true)
                val fw = cached.image
                val chunkBytes = FirmwareLoaderKnownGood.DEFAULT_CHUNK_PAYLOAD_BYTES
                val skipReset = FirmwareLoaderKnownGood.DEFAULT_SKIP_VENDOR_RESET
                val useUrb = FirmwareLoaderKnownGood.DEFAULT_USE_USB_REQUEST_URB

                _uiState.update {
                    it.copy(
                        phase = SwitchPhase.UploadingFirmware(fwSummaryDev),
                        firmwareState = it.firmwareState.copy(
                            isUploading = true,
                            firmwareRunning = null,
                            lastComReg0Value = null,
                            statusNote = "Uploading firmware to MT7601U...",
                        ),
                    )
                }

                val fwOutcome = FirmwareLoaderKnownGood.loadFirmware(
                    manager = manager,
                    device = devStep3,
                    fw = fw,
                    chunkPayloadBytes = chunkBytes,
                    skipVendorReset = skipReset,
                    useUsbRequestUrb = useUrb,
                    log = ::appendLog,
                )
                when (fwOutcome) {
                    is FirmwareLoaderKnownGood.FirmwareLoadOutcome.Completed -> {
                        val running = fwOutcome.running
                        val lastReg0 = fwOutcome.comReg0Value
                        _uiState.update {
                            it.copy(
                                firmwareState = it.firmwareState.copy(
                                    isUploading = false,
                                    firmwareRunning = running,
                                    lastComReg0Value = lastReg0,
                                    statusNote = if (running) {
                                        "Firmware running (COM_REG0=0x00000001)"
                                    } else {
                                        "COM_REG0=${lastReg0?.let { v -> Mt7601uProtocol.formatU32Hex(v) } ?: "N/A"} (not running)"
                                    },
                                ),
                                phase = SwitchPhase.FirmwareLoaded(
                                    device = fwSummaryDev,
                                    running = running,
                                    comReg0Value = lastReg0,
                                ),
                            )
                        }
                        val reg0Hex = lastReg0?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        appendStepSummary(
                            step = 3,
                            passed = running,
                            keyLine2 = "COM_REG0=$reg0Hex | fw_ver=0x%04X | build=0x%04X".format(fw.fwVer, fw.buildVer),
                            keyLine3 = "ILM=${fw.ilmBody.size}B + DLM=${fw.dlmBody.size}B + IVB=${fw.ivb.size}B",
                            statusLine4 = "chunk=${chunkBytes}B skip_reset=$skipReset urb=$useUrb",
                            errorCode = if (running) "NONE" else "COM_REG0_TIMEOUT ($reg0Hex)",
                        )
                        if (!running) {
                            failSwitch("Firmware did not start (COM_REG0=$reg0Hex)", "Expected MT_MCU_COM_REG0 == 1.")
                            failRunAll(3, "Upload Firmware (mt7601u.bin)", "COM_REG0_TIMEOUT ($reg0Hex)")
                            return@launch
                        }
                        markStepPassed(3)
                    }

                    is FirmwareLoaderKnownGood.FirmwareLoadOutcome.Failed -> {
                        failFirmwareUpload(fwOutcome.message, fwOutcome.detail)
                        failRunAll(3, "Upload Firmware (mt7601u.bin)", fwOutcome.message)
                        return@launch
                    }
                }
            }

            // ---------- STEP 4: READ EEPROM / MAC ----------
            updateStepStatus(4, StepRunStatus.RUNNING)
            val devStep4 = findTargetWifiUsbDevice()
            if (devStep4 == null) {
                failSwitch("MT7601U (148F:7601) not attached before Step 4", null)
                appendStepSummary(4, false, "148F:7601 not attached", "MAC=N/A | EEPROM=N/A", "Action: Re-attach device", "DEVICE_NOT_FOUND")
                failRunAll(4, "Read EEPROM / MAC", "DEVICE_NOT_FOUND")
                return@launch
            }
            if (!ensureDevicePermission(manager, devStep4, "148F:7601")) {
                appendStepSummary(4, false, "USB permission denied", "MAC=N/A", "Grant USB Host permission", "USB_PERMISSION_DENIED")
                failRunAll(4, "Read EEPROM / MAC", "USB_PERMISSION_DENIED")
                return@launch
            }
            val summary4 = devStep4.toSummary(true)
            _uiState.update {
                it.copy(
                    isReadingEeprom = true,
                    eepromStatusNote = "Reading EEPROM / MAC via eFuse...",
                    phase = SwitchPhase.ReadingEeprom(summary4),
                )
            }
            appendLog(LogLevel.STEP, "Step 4: Read EEPROM / MAC (following Linux mt7601u init.c / eeprom.c)", null)
            when (
                val eepromOutcome = Mt7601uEepromReader.readEepromAndMac(
                    manager = manager,
                    device = devStep4,
                    log = ::appendLog,
                )
            ) {
                is Mt7601uEepromReader.EepromReadOutcome.Completed -> {
                    val result = eepromOutcome.result
                    recordFactoryMacFromEeprom(result)
                    _uiState.update {
                        it.copy(
                            isReadingEeprom = false,
                            mt7601uEepromResult = result,
                            eepromStatusNote = "MAC=${result.macAddress} · EEPROM=0x%02X · FAE=0x%02X".format(
                                result.eepromVersion,
                                result.faeVersion,
                            ),
                            phase = SwitchPhase.EepromRead(summary4, result),
                        )
                    }
                    appendStepSummary(
                        step = 4,
                        passed = true,
                        keyLine2 = "MAC=${result.macAddress} | ChipID=0x%04X".format(result.chipId),
                        keyLine3 = "EEPROM=0x%02X | FAE=0x%02X | eFuseSEL=${result.efuseSelPresent}".format(
                            result.eepromVersion,
                            result.faeVersion,
                        ),
                        statusLine4 = "Read ${result.rawBytes.size}B (16 blocks x 16B)",
                        errorCode = "NONE",
                    )
                    markStepPassed(4, macAddress = result.macAddress)
                }

                is Mt7601uEepromReader.EepromReadOutcome.FirmwareNotRunning -> {
                    val regHex = eepromOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                    _uiState.update {
                        it.copy(
                            isReadingEeprom = false,
                            eepromStatusNote = msg,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = false,
                                lastComReg0Value = eepromOutcome.comReg0Value,
                            ),
                        )
                    }
                    failSwitch("COM_REG0 != 1", msg)
                    appendStepSummary(4, false, "COM_REG0=$regHex (!= 1)", "MAC=N/A | EEPROM=N/A", "Action: Run Step 3", "COM_REG0=$regHex")
                    failRunAll(4, "Read EEPROM / MAC", "COM_REG0=$regHex")
                    return@launch
                }

                is Mt7601uEepromReader.EepromReadOutcome.ChipNotResponding -> {
                    _uiState.update {
                        it.copy(isReadingEeprom = false, eepromStatusNote = eepromOutcome.message)
                    }
                    failSwitch(
                        eepromOutcome.message,
                        "Register ${eepromOutcome.registerName} (0x%04X) returned ${eepromOutcome.returnCode}.".format(eepromOutcome.offset),
                    )
                    appendStepSummary(
                        step = 4,
                        passed = false,
                        keyLine2 = "Chip not responding at ${eepromOutcome.registerName} (0x%04X)".format(eepromOutcome.offset),
                        keyLine3 = "MAC=N/A | EEPROM=N/A",
                        statusLine4 = "Action: Unplug/replug dongle and retry",
                        errorCode = "ret=${eepromOutcome.returnCode}",
                    )
                    failRunAll(4, "Read EEPROM / MAC", "ret=${eepromOutcome.returnCode}")
                    return@launch
                }

                is Mt7601uEepromReader.EepromReadOutcome.Failed -> {
                    _uiState.update {
                        it.copy(isReadingEeprom = false, eepromStatusNote = eepromOutcome.message)
                    }
                    failSwitch(eepromOutcome.message, eepromOutcome.detail)
                    appendStepSummary(4, false, "EEPROM read failed", "MAC=N/A", "Aborted", eepromOutcome.message)
                    failRunAll(4, "Read EEPROM / MAC", eepromOutcome.message)
                    return@launch
                }
            }

            // ---------- STEP 5: MCU COMMAND TEST ----------
            updateStepStatus(5, StepRunStatus.RUNNING)
            val devStep5 = findTargetWifiUsbDevice()
            if (devStep5 == null) {
                failSwitch("MT7601U (148F:7601) not attached before Step 5", null)
                appendStepSummary(5, false, "148F:7601 not attached", "CMD=CMD_FUN_SET_OP", "Action: Re-attach device", "DEVICE_NOT_FOUND")
                failRunAll(5, "MCU Command Test", "DEVICE_NOT_FOUND")
                return@launch
            }
            if (!ensureDevicePermission(manager, devStep5, "148F:7601")) {
                appendStepSummary(5, false, "USB permission denied", "CMD=CMD_FUN_SET_OP", "Grant USB Host permission", "USB_PERMISSION_DENIED")
                failRunAll(5, "MCU Command Test", "USB_PERMISSION_DENIED")
                return@launch
            }
            val summary5 = devStep5.toSummary(true)
            _uiState.update {
                it.copy(
                    isTestingMcu = true,
                    mcuStatusNote = "Sending CMD_FUN_SET_OP (Q_SELECT=1) on 0x08...",
                    phase = SwitchPhase.TestingMcu(summary5),
                )
            }
            appendLog(LogLevel.STEP, "Step 5: MCU command test (following Linux mt7601u mcu.c / dma.h)", null)
            when (
                val recovery = Mt7601uUsbRecoveryHelper.runMcuTestWithResetRetry(
                    manager = manager,
                    device = devStep5,
                    cachedFirmware = cached?.image,
                    log = ::appendLog,
                )
            ) {
                is Mt7601uUsbRecoveryHelper.McuRecoveryResult.Success -> {
                    val result = recovery.result
                    _uiState.update {
                        it.copy(
                            isTestingMcu = false,
                            mt7601uMcuTestResult = result,
                            mcuStatusNote = "${result.summaryHeadline} (${result.rxBytesCount}B in ${result.elapsedMs}ms)",
                            phase = SwitchPhase.McuTested(summary5, result),
                        )
                    }
                    appendStepSummary(
                        step = 5,
                        passed = true,
                        keyLine2 = "${result.summaryHeadline} | tx_seq=${result.seq} rx_seq=${result.parsedRxSeq ?: "N/A"}",
                        keyLine3 = "rx=${result.rxBytesCount}B ret=${result.rxReturnCode} time=${result.elapsedMs}ms evt=${result.parsedEvtType ?: "N/A"}",
                        statusLine4 = if (recovery.resetPerformed) "Q_SELECT=1 recovered after USB reset" else "Q_SELECT=1 on EP 0x08 -> EP 0x85",
                        errorCode = "NONE",
                    )
                    markStepPassed(5)
                }

                is Mt7601uUsbRecoveryHelper.McuRecoveryResult.ReplugRequired -> {
                    _uiState.update {
                        it.copy(isTestingMcu = false, mcuStatusNote = recovery.message)
                    }
                    failSwitch(recovery.message, recovery.detail)
                    appendStepSummary(5, false, recovery.message, "CMD=CMD_FUN_SET_OP", "Action: ${recovery.message}", recovery.detail)
                    failRunAll(5, "MCU Command Test", recovery.message)
                    return@launch
                }
            }

            // ---------- STEP 6: MAC INIT ----------
            updateStepStatus(6, StepRunStatus.RUNNING)
            val devStep6 = findTargetWifiUsbDevice()
            if (devStep6 == null) {
                failSwitch("MT7601U (148F:7601) not attached before Step 6", null)
                appendStepSummary(6, false, "148F:7601 not attached", "MAC=N/A", "Action: Re-attach device", "DEVICE_NOT_FOUND")
                failRunAll(6, "MAC Init", "DEVICE_NOT_FOUND")
                return@launch
            }
            if (!ensureDevicePermission(manager, devStep6, "148F:7601")) {
                appendStepSummary(6, false, "USB permission denied", "MAC=N/A", "Grant USB Host permission", "USB_PERMISSION_DENIED")
                failRunAll(6, "MAC Init", "USB_PERMISSION_DENIED")
                return@launch
            }
            val summary6 = devStep6.toSummary(true)
            _uiState.update {
                it.copy(
                    isInitializingMac = true,
                    macInitStatusNote = "Programming MAC address, mac_reg table & RX EP 0x84...",
                    phase = SwitchPhase.InitializingMac(summary6),
                )
            }
            appendLog(LogLevel.STEP, "Step 6: MAC init (following Linux mt7601u init.c / initvals.h / mac.c / dma.c)", null)
            when (
                val macOutcome = Mt7601uMacInitializer.initMac(
                    manager = manager,
                    device = devStep6,
                    cachedEeprom = _uiState.value.mt7601uEepromResult,
                    log = ::appendLog,
                )
            ) {
                is Mt7601uMacInitializer.MacInitOutcome.Completed -> {
                    val result = macOutcome.result
                    _uiState.update {
                        it.copy(
                            isInitializingMac = false,
                            mt7601uEepromResult = it.mt7601uEepromResult ?: macOutcome.eepromLoaded,
                            mt7601uMacInitResult = result,
                            macInitStatusNote = "${result.summaryHeadline} · ${result.registersWritten} regs · ${result.mismatches.size} diff(s) · EP 0x%02X ready".format(
                                result.rxEndpointAddress,
                            ),
                            phase = SwitchPhase.MacInitialized(summary6, result),
                        )
                    }
                    appendStepSummary(
                        step = 6,
                        passed = true,
                        keyLine2 = "MAC=${result.macAddress} | regs=${result.registersWritten} | diffs=${result.mismatches.size}",
                        keyLine3 = "EP_RX=0x%02X (${result.rxMaxPacketSize}B, URB=${result.rxUrbSize}B) USB_DMA_CFG=${Mt7601uProtocol.formatU32Hex(result.usbDmaCfgValue)}".format(result.rxEndpointAddress),
                        statusLine4 = "MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlValue)} (RX/TX/RF=OFF)",
                        errorCode = if (result.mismatches.isEmpty()) "NONE" else "READ_BACK_DIFF(${result.mismatches.size})",
                    )
                    markStepPassed(6, macAddress = result.macAddress)
                }

                is Mt7601uMacInitializer.MacInitOutcome.FirmwareNotRunning -> {
                    val regHex = macOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                    _uiState.update {
                        it.copy(
                            isInitializingMac = false,
                            macInitStatusNote = msg,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = false,
                                lastComReg0Value = macOutcome.comReg0Value,
                            ),
                        )
                    }
                    failSwitch("COM_REG0 != 1", msg)
                    appendStepSummary(6, false, "COM_REG0=$regHex (!= 1)", "MAC=N/A", "Action: Run Step 3", "COM_REG0=$regHex")
                    failRunAll(6, "MAC Init", "COM_REG0=$regHex")
                    return@launch
                }

                is Mt7601uMacInitializer.MacInitOutcome.FailFastError -> {
                    _uiState.update {
                        it.copy(isInitializingMac = false, macInitStatusNote = macOutcome.message)
                    }
                    failSwitch(macOutcome.message, "${macOutcome.stepOrRegister}: ${macOutcome.detail}")
                    appendStepSummary(6, false, "Failed at ${macOutcome.stepOrRegister}", "MAC init aborted", "Action: Unplug/replug dongle", macOutcome.detail)
                    failRunAll(6, "MAC Init", macOutcome.detail)
                    return@launch
                }
            }

            // ---------- STEP 7: BBP CHECK + WCID INIT ----------
            updateStepStatus(7, StepRunStatus.RUNNING)
            val devStep7 = findTargetWifiUsbDevice()
            if (devStep7 == null) {
                failSwitch("MT7601U (148F:7601) not attached before Step 7", null)
                appendStepSummary(7, false, "148F:7601 not attached", "BBP R0: not polled", "Action: Re-attach device", "DEVICE_NOT_FOUND")
                failRunAll(7, "BBP Check + WCID Init", "DEVICE_NOT_FOUND")
                return@launch
            }
            if (!ensureDevicePermission(manager, devStep7, "148F:7601")) {
                appendStepSummary(7, false, "USB permission denied", "BBP R0: not polled", "Grant USB Host permission", "USB_PERMISSION_DENIED")
                failRunAll(7, "BBP Check + WCID Init", "USB_PERMISSION_DENIED")
                return@launch
            }
            val summary7 = devStep7.toSummary(true)
            _uiState.update {
                it.copy(
                    isCheckingBbpWcid = true,
                    bbpWcidStatusNote = "Polling BBP R0 & clearing WCID/Key/WCID-attr memory...",
                    phase = SwitchPhase.CheckingBbpWcid(summary7),
                )
            }
            appendBothDirect(
                LogLevel.STEP,
                "Step 7: BBP check + WCID init (auto: serial 0x00030000 -> parallel 0x000B0000 -> reset fallback)",
                null,
            )
            when (
                val bbpOutcome = Mt7601uBbpWcidInitializer.runBbpCheckAndWcidInit(
                    manager = manager,
                    device = devStep7,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                )
            ) {
                is Mt7601uBbpWcidInitializer.BbpWcidOutcome.Completed -> {
                    val result = bbpOutcome.result
                    _uiState.update { st ->
                        st.copy(
                            isCheckingBbpWcid = false,
                            mt7601uBbpWcidResult = result,
                            bbpWcidStatusNote = "${result.summaryHeadline} · mode=${result.bbpModeUsed} · ${result.totalWordsWritten} words cleared · ${result.mismatches.size} diff(s)",
                            phase = SwitchPhase.BbpWcidInitialized(summary7, result),
                        )
                    }
                    markStepPassed(
                        step = 7,
                        bbpR0Byte = result.bbpVersionByte,
                        bbpModeUsed = result.bbpModeUsed,
                    )
                }

                is Mt7601uBbpWcidInitializer.BbpWcidOutcome.FirmwareNotRunning -> {
                    val regHex = bbpOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                    _uiState.update {
                        it.copy(
                            isCheckingBbpWcid = false,
                            bbpWcidStatusNote = msg,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = false,
                                lastComReg0Value = bbpOutcome.comReg0Value,
                            ),
                        )
                    }
                    failSwitch("COM_REG0 != 1", msg)
                    failRunAll(7, "BBP Check + WCID Init", "COM_REG0=$regHex")
                    return@launch
                }

                is Mt7601uBbpWcidInitializer.BbpWcidOutcome.BbpNotReady -> {
                    _uiState.update {
                        it.copy(isCheckingBbpWcid = false, bbpWcidStatusNote = bbpOutcome.message)
                    }
                    failSwitch(
                        bbpOutcome.message,
                        "MT_BBP_CSR_CFG (0x101C) R0 remained 0x%02X (%d tries, modes=%s, fallback=%s)".format(
                            bbpOutcome.lastR0Value,
                            bbpOutcome.attempts,
                            bbpOutcome.modesSummary,
                            if (bbpOutcome.fallbackResetUsed) "used" else "not used",
                        ),
                    )
                    failRunAll(7, "BBP Check + WCID Init", "BBP R0=0x%02X".format(bbpOutcome.lastR0Value))
                    return@launch
                }

                is Mt7601uBbpWcidInitializer.BbpWcidOutcome.FailFastError -> {
                    _uiState.update {
                        it.copy(isCheckingBbpWcid = false, bbpWcidStatusNote = bbpOutcome.message)
                    }
                    failSwitch(bbpOutcome.message, "${bbpOutcome.stepOrRegister}: ${bbpOutcome.detail}")
                    failRunAll(7, "BBP Check + WCID Init", bbpOutcome.detail)
                    return@launch
                }
            }

            // ---------- STEP 8: BBP INIT ----------
            updateStepStatus(8, StepRunStatus.RUNNING)
            val devStep8 = findTargetWifiUsbDevice()
            if (devStep8 == null) {
                failSwitch("MT7601U (148F:7601) not attached before Step 8", null)
                appendStepSummary(
                    step = 8,
                    passed = false,
                    keyLine2 = "RegsWritten=0/${Mt7601uBbpInitializer.BBP_INIT_TABLE.size}",
                    keyLine3 = "Mismatches=0 | 148F:7601 not attached",
                    statusLine4 = "BBP_R0=N/A | MAC_SYS_CTRL=N/A",
                    errorCode = "DEVICE_NOT_FOUND",
                )
                failRunAll(8, "BBP Init", "DEVICE_NOT_FOUND")
                return@launch
            }
            if (!ensureDevicePermission(manager, devStep8, "148F:7601")) {
                appendStepSummary(
                    step = 8,
                    passed = false,
                    keyLine2 = "RegsWritten=0/${Mt7601uBbpInitializer.BBP_INIT_TABLE.size}",
                    keyLine3 = "Mismatches=0 | USB permission denied",
                    statusLine4 = "BBP_R0=N/A | MAC_SYS_CTRL=N/A",
                    errorCode = "USB_PERMISSION_DENIED",
                )
                failRunAll(8, "BBP Init", "USB_PERMISSION_DENIED")
                return@launch
            }
            val summary8 = devStep8.toSummary(true)
            _uiState.update {
                it.copy(
                    isInitializingBbp = true,
                    bbpInitStatusNote = "Writing bbp_common_vals + bbp_chip_vals via serial CSR 0x101C...",
                    phase = SwitchPhase.InitializingBbp(summary8),
                )
            }
            appendBothDirect(
                LogLevel.STEP,
                "Step 8: BBP init (following Linux mt7601u initvals.h / init.c via serial CSR)",
                null,
            )
            when (
                val bbpInitOutcome = Mt7601uBbpInitializer.initBbp(
                    manager = manager,
                    device = devStep8,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                )
            ) {
                is Mt7601uBbpInitializer.BbpInitOutcome.Completed -> {
                    val result = bbpInitOutcome.result
                    _uiState.update { st ->
                        st.copy(
                            isInitializingBbp = false,
                            mt7601uBbpInitResult = result,
                            bbpInitStatusNote = "${result.summaryHeadline} · R0=0x%02X · ${result.mismatches.size} mismatch(es) (ignored)".format(
                                result.bbpVersionByte,
                            ),
                            phase = SwitchPhase.BbpInitialized(summary8, result),
                        )
                    }
                    markStepPassed(
                        step = 8,
                        bbpR0Byte = result.bbpVersionByte,
                        bbpRegsWritten = result.registersWritten,
                        bbpMismatchesCount = result.mismatches.size,
                    )
                }

                is Mt7601uBbpInitializer.BbpInitOutcome.FirmwareNotRunning -> {
                    val regHex = bbpInitOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                    _uiState.update {
                        it.copy(
                            isInitializingBbp = false,
                            bbpInitStatusNote = msg,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = false,
                                lastComReg0Value = bbpInitOutcome.comReg0Value,
                            ),
                        )
                    }
                    failSwitch("COM_REG0 != 1", msg)
                    failRunAll(8, "BBP Init", "COM_REG0=$regHex")
                    return@launch
                }

                is Mt7601uBbpInitializer.BbpInitOutcome.FailFastError -> {
                    _uiState.update {
                        it.copy(isInitializingBbp = false, bbpInitStatusNote = bbpInitOutcome.message)
                    }
                    failSwitch(bbpInitOutcome.message, "${bbpInitOutcome.stepOrRegister}: ${bbpInitOutcome.detail}")
                    failRunAll(8, "BBP Init", bbpInitOutcome.detail)
                    return@launch
                }
            }

            // ---------- STEP 9: RF INIT ----------
            updateStepStatus(9, StepRunStatus.RUNNING)
            val devStep9 = findTargetWifiUsbDevice()
            if (devStep9 == null) {
                failSwitch("MT7601U (148F:7601) not attached before Step 9", null)
                appendStepSummary(
                    step = 9,
                    passed = false,
                    keyLine2 = "RegsWritten=0/${Mt7601uRfInitializer.TOTAL_RF_INIT_ENTRIES}",
                    keyLine3 = "Mismatches=0 | 148F:7601 not attached",
                    statusLine4 = "BBP_R0=N/A | MAC_SYS_CTRL=N/A",
                    errorCode = "DEVICE_NOT_FOUND",
                )
                failRunAll(9, "RF Init", "DEVICE_NOT_FOUND")
                return@launch
            }
            if (!ensureDevicePermission(manager, devStep9, "148F:7601")) {
                appendStepSummary(
                    step = 9,
                    passed = false,
                    keyLine2 = "RegsWritten=0/${Mt7601uRfInitializer.TOTAL_RF_INIT_ENTRIES}",
                    keyLine3 = "Mismatches=0 | USB permission denied",
                    statusLine4 = "BBP_R0=N/A | MAC_SYS_CTRL=N/A",
                    errorCode = "USB_PERMISSION_DENIED",
                )
                failRunAll(9, "RF Init", "USB_PERMISSION_DENIED")
                return@launch
            }
            val summary9 = devStep9.toSummary(true)
            _uiState.update {
                it.copy(
                    isInitializingRf = true,
                    rfInitStatusNote = "Writing RF B0 R12 + rf_central + rf_channel + rf_vga via MT_RF_CSR_CFG 0x0500...",
                    phase = SwitchPhase.InitializingRf(summary9),
                )
            }
            appendBothDirect(
                LogLevel.STEP,
                "Step 9: RF init (following Linux mt7601u regs.h / phy.c / initvals_phy.h via MT_RF_CSR_CFG 0x0500)",
                null,
            )
            val eepromBytesStep9 = _uiState.value.mt7601uEepromResult?.rawBytes
            when (
                val rfInitOutcome = Mt7601uRfInitializer.initRf(
                    manager = manager,
                    device = devStep9,
                    eepromBytes = eepromBytesStep9,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                )
            ) {
                is Mt7601uRfInitializer.RfInitOutcome.Completed -> {
                    val result = rfInitOutcome.result
                    _uiState.update { st ->
                        val list = st.runAllState.stepStatuses.toMutableList()
                        list[8] = StepRunStatus.PASS
                        st.copy(
                            isInitializingRf = false,
                            mt7601uRfInitResult = result,
                            rfInitStatusNote = "${result.summaryHeadline} · B0_R12=0x%02X · ${result.mismatches.size} mismatch(es)".format(
                                result.rfFreqOff,
                            ),
                            phase = SwitchPhase.RfInitialized(summary9, result),
                            runAllState = st.runAllState.copy(
                                stepStatuses = list,
                                bbpR0Byte = result.bbpVersionByte,
                                rfRegsWritten = result.registersWritten,
                                rfMismatchesCount = result.mismatches.size,
                                rfFreqOff = result.rfFreqOff,
                            ),
                        )
                    }
                }

                is Mt7601uRfInitializer.RfInitOutcome.FirmwareNotRunning -> {
                    val regHex = rfInitOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                    _uiState.update {
                        it.copy(
                            isInitializingRf = false,
                            rfInitStatusNote = msg,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = false,
                                lastComReg0Value = rfInitOutcome.comReg0Value,
                            ),
                        )
                    }
                    failSwitch("COM_REG0 != 1", msg)
                    failRunAll(9, "RF Init", "COM_REG0=$regHex")
                    return@launch
                }

                is Mt7601uRfInitializer.RfInitOutcome.FailFastError -> {
                    _uiState.update {
                        it.copy(isInitializingRf = false, rfInitStatusNote = rfInitOutcome.message)
                    }
                    failSwitch(rfInitOutcome.message, "${rfInitOutcome.stepOrRegister}: ${rfInitOutcome.detail}")
                    failRunAll(9, "RF Init", rfInitOutcome.detail)
                    return@launch
                }
            }

            // ---------- STEP 10: CALIBRATION ----------
            updateStepStatus(10, StepRunStatus.RUNNING)
            val devStep10 = findTargetWifiUsbDevice()
            if (devStep10 == null) {
                failSwitch("MT7601U (148F:7601) not attached before Step 10", null)
                appendStepSummary(
                    step = 10,
                    passed = false,
                    keyLine2 = "ItemsDone=0/${Mt7601uCalibrator.TOTAL_ACTIVE_ITEMS} (e,k skipped) | FailedItem=DEVICE_NOT_FOUND",
                    keyLine3 = "148F:7601 not attached before Step 10",
                    statusLine4 = "MAC_SYS_CTRL=N/A | BBP_R0=N/A",
                    errorCode = "DEVICE_NOT_FOUND",
                )
                failRunAll(10, "Calibration", "DEVICE_NOT_FOUND")
                return@launch
            }
            if (!ensureDevicePermission(manager, devStep10, "148F:7601")) {
                appendStepSummary(
                    step = 10,
                    passed = false,
                    keyLine2 = "ItemsDone=0/${Mt7601uCalibrator.TOTAL_ACTIVE_ITEMS} (e,k skipped) | FailedItem=USB_PERMISSION_DENIED",
                    keyLine3 = "USB permission denied for 148F:7601",
                    statusLine4 = "MAC_SYS_CTRL=N/A | BBP_R0=N/A",
                    errorCode = "USB_PERMISSION_DENIED",
                )
                failRunAll(10, "Calibration", "USB_PERMISSION_DENIED")
                return@launch
            }
            val summary10 = devStep10.toSummary(true)
            _uiState.update {
                it.copy(
                    isCalibrating = true,
                    calStatusNote = "Running Step 10 calibration (a..n, skipping rxdc_cal e,k)...",
                    phase = SwitchPhase.Calibrating(summary10),
                )
            }
            appendBothDirect(
                LogLevel.STEP,
                "Step 10: Calibration (following Linux mt7601u phy.c/mcu.c/init.c; rxdc_cal e,k skipped; MAC_SYS_CTRL stays 0x00000000)",
                null,
            )
            val eepromBytesStep10 = _uiState.value.mt7601uEepromResult?.rawBytes
            when (
                val calOutcome = Mt7601uCalibrator.runCalibration(
                    manager = manager,
                    device = devStep10,
                    eepromBytes = eepromBytesStep10,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                )
            ) {
                is Mt7601uCalibrator.CalOutcome.Completed -> {
                    val result = calOutcome.result
                    _uiState.update { st ->
                        val list = st.runAllState.stepStatuses.toMutableList()
                        list[9] = StepRunStatus.PASS
                        st.copy(
                            isCalibrating = false,
                            mt7601uCalResult = result,
                            calStatusNote = "${result.summaryHeadline} · currTemp=${result.currTemp} · BBP_R0=0x%02X".format(
                                result.bbpVersionByte,
                            ),
                            phase = SwitchPhase.Calibrated(summary10, result),
                            runAllState = st.runAllState.copy(
                                stepStatuses = list,
                                bbpR0Byte = result.bbpVersionByte,
                                calItemsDone = result.itemsDone,
                                calTemp = result.currTemp,
                            ),
                        )
                    }
                }

                is Mt7601uCalibrator.CalOutcome.FirmwareNotRunning -> {
                    val regHex = calOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                    _uiState.update {
                        it.copy(
                            isCalibrating = false,
                            calStatusNote = msg,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = false,
                                lastComReg0Value = calOutcome.comReg0Value,
                            ),
                        )
                    }
                    failSwitch("COM_REG0 != 1", msg)
                    failRunAll(10, "Calibration", "COM_REG0=$regHex")
                    return@launch
                }

                is Mt7601uCalibrator.CalOutcome.FailFastError -> {
                    _uiState.update {
                        it.copy(
                            isCalibrating = false,
                            calStatusNote = "${calOutcome.failedItem}: ${calOutcome.detail}",
                        )
                    }
                    failSwitch(calOutcome.message, "${calOutcome.failedItem}: ${calOutcome.detail}")
                    failRunAll(10, "Calibration", "${calOutcome.failedItem}: ${calOutcome.detail}")
                    return@launch
                }
            }

            // ---------- STEP 11: RXDC CAL ----------
            updateStepStatus(11, StepRunStatus.RUNNING)
            val devStep11 = findTargetWifiUsbDevice()
            if (devStep11 == null) {
                failSwitch("148F:7601 disconnected before Step 11", null)
                appendStepSummary(11, false, "CallsRan=none | Items=0", "148F:7601 disconnected", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", "DEVICE_NOT_FOUND")
                failRunAll(11, "RXDC Cal", "DEVICE_NOT_FOUND")
                return@launch
            }
            if (!ensureDevicePermission(manager, devStep11, "148F:7601 (Step 11)")) {
                failSwitch("USB permission denied for Step 11", null)
                appendStepSummary(11, false, "CallsRan=none | Items=0", "Permission denied", "MAC_SYS_CTRL=N/A | BBP_R0=N/A", "PERMISSION_DENIED")
                failRunAll(11, "RXDC Cal", "PERMISSION_DENIED")
                return@launch
            }
            val summary11 = devStep11.toSummary(true)
            _uiState.update {
                it.copy(
                    isRunningRxdcCal = true,
                    rxdcCalRestoreFailed = false,
                    rxdcCalStatusNote = "Running Step 11 rxdc_cal + full Linux init_cal (e,k active)...",
                    phase = SwitchPhase.RunningRxdcCal(summary11),
                )
            }
            appendBothDirect(
                LogLevel.STEP,
                "Step 11: RXDC Calibration (Linux mt7601u_rxdc_cal e,k active + full init_cal a..n; ENABLE_RX=0x00000008 only in rxdc_cal)",
                null,
            )
            val eepromBytesStep11 = _uiState.value.mt7601uEepromResult?.rawBytes
            try {
                when (
                    val rxdcOutcome = Mt7601uRxdcCalibrator.runRxdcCalibration(
                        manager = manager,
                        device = devStep11,
                        eepromBytes = eepromBytesStep11,
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                        onMacRestoreCriticalError = { critMsg ->
                            _uiState.update { st ->
                                st.copy(
                                    rxdcCalRestoreFailed = true,
                                    rxdcCalStatusNote = critMsg,
                                )
                            }
                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                        },
                    )
                ) {
                    is Mt7601uRxdcCalibrator.RxdcCalOutcome.Completed -> {
                        val result = rxdcOutcome.result
                        _uiState.update { st ->
                            val list = st.runAllState.stepStatuses.toMutableList()
                            list[10] = StepRunStatus.PASS
                            st.copy(
                                isRunningRxdcCal = false,
                                rxdcCalRestoreFailed = false,
                                mt7601uRxdcCalResult = result,
                                rxdcCalStatusNote = "${result.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)} · BBP_R0=0x%02X".format(
                                    result.bbpVersionByte,
                                ),
                                phase = SwitchPhase.RxdcCalibrated(summary11, result),
                                runAllState = st.runAllState.copy(
                                    stepStatuses = list,
                                    bbpR0Byte = result.bbpVersionByte,
                                    rxdcCallsRan = result.callsRan.size,
                                    rxdcPollsE = result.callE?.pollsUsed,
                                    rxdcPollsK = result.callK?.pollsUsed,
                                ),
                            )
                        }
                    }

                    is Mt7601uRxdcCalibrator.RxdcCalOutcome.FirmwareNotRunning -> {
                        val regHex = rxdcOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                        _uiState.update {
                            it.copy(
                                isRunningRxdcCal = false,
                                rxdcCalStatusNote = msg,
                                firmwareState = it.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = rxdcOutcome.comReg0Value,
                                ),
                            )
                        }
                        failSwitch("COM_REG0 != 1", msg)
                        failRunAll(11, "RXDC Cal", "COM_REG0=$regHex")
                        return@launch
                    }

                    is Mt7601uRxdcCalibrator.RxdcCalOutcome.FailFastError -> {
                        val critMsg = if (rxdcOutcome.restoreFailed) {
                            val macStr = rxdcOutcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${rxdcOutcome.detail}"
                        } else {
                            "${rxdcOutcome.failedItem}: ${rxdcOutcome.detail}"
                        }
                        _uiState.update {
                            it.copy(
                                isRunningRxdcCal = false,
                                rxdcCalRestoreFailed = rxdcOutcome.restoreFailed,
                                rxdcCalStatusNote = critMsg,
                            )
                        }
                        failSwitch(
                            message = if (rxdcOutcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else rxdcOutcome.message,
                            detail = critMsg,
                        )
                        failRunAll(11, "RXDC Cal", critMsg)
                        return@launch
                    }
                }

                // ---------- STEP 12: PASSIVE SCAN (RX-ONLY) ----------
                updateStepStatus(12, StepRunStatus.RUNNING)
                val device12 = findTargetWifiUsbDevice()
                if (device12 == null) {
                    failSwitch("148F:7601 disconnected", "USB device detached before Step 12")
                    failRunAll(12, "Passive Scan", "DEVICE_NOT_FOUND")
                    return@launch
                }
                if (!ensureDevicePermission(manager, device12, "148F:7601 Step 12")) {
                    failSwitch("USB permission denied", "Permission required for 148F:7601")
                    failRunAll(12, "Passive Scan", "PERMISSION_DENIED")
                    return@launch
                }

                val summary12 = device12.toSummary(true)
                _uiState.update {
                    it.copy(
                        isRunningPassiveScan = true,
                        passiveScanRestoreFailed = false,
                        passiveScanStatusNote = "Running Step 12 passive scan (ch 1..13; listen-only, NO TX)...",
                        phase = SwitchPhase.ScanningPassive(summary12),
                    )
                }

                when (
                    val scanOutcome = Mt7601uPassiveScanner.runPassiveScan(
                        manager = manager,
                        device = device12,
                        eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                        onMacRestoreCriticalError = { critMsg ->
                            _uiState.update { st ->
                                st.copy(
                                    passiveScanRestoreFailed = true,
                                    passiveScanStatusNote = critMsg,
                                )
                            }
                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                        },
                    )
                ) {
                    is Mt7601uPassiveScanner.PassiveScanOutcome.Completed -> {
                        val scanResult = scanOutcome.result
                        _uiState.update { st ->
                            val list = st.runAllState.stepStatuses.toMutableList()
                            list[11] = StepRunStatus.PASS
                            st.copy(
                                isRunningPassiveScan = false,
                                passiveScanRestoreFailed = false,
                                mt7601uPassiveScanResult = scanResult,
                                scannedNetworks = WifiNetworkListMerger.merge(
                                    passiveResult = scanResult,
                                    activeResult = st.mt7601uActiveScanResult,
                                    savedSsids = st.savedSsids,
                                ),
                                passiveScanStatusNote = "${scanResult.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(scanResult.macSysCtrlFinal)} · ${scanResult.elapsedMs}ms",
                                phase = SwitchPhase.PassiveScanCompleted(summary12, scanResult),
                                runAllState = st.runAllState.copy(
                                    stepStatuses = list,
                                    passiveScanNetworksFound = scanResult.networks.size,
                                    passiveScanFramesTotal = scanResult.totalFrames,
                                ),
                            )
                        }
                    }

                    is Mt7601uPassiveScanner.PassiveScanOutcome.FirmwareNotRunning -> {
                        val regHex = scanOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                        _uiState.update {
                            it.copy(
                                isRunningPassiveScan = false,
                                passiveScanStatusNote = msg,
                                firmwareState = it.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = scanOutcome.comReg0Value,
                                ),
                            )
                        }
                        failSwitch("COM_REG0 != 1", msg)
                        failRunAll(12, "Passive Scan", "COM_REG0=$regHex")
                        return@launch
                    }

                    is Mt7601uPassiveScanner.PassiveScanOutcome.FailFastError -> {
                        val critMsg = if (scanOutcome.restoreFailed) {
                            val macStr = scanOutcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${scanOutcome.detail}"
                        } else {
                            "${scanOutcome.stage}: ${scanOutcome.detail}"
                        }
                        _uiState.update { st ->
                            st.copy(
                                isRunningPassiveScan = false,
                                passiveScanRestoreFailed = scanOutcome.restoreFailed,
                                mt7601uPassiveScanResult = scanOutcome.partialResult ?: st.mt7601uPassiveScanResult,
                                passiveScanStatusNote = critMsg,
                                runAllState = st.runAllState.copy(
                                    passiveScanNetworksFound = scanOutcome.partialResult?.networks?.size
                                        ?: st.runAllState.passiveScanNetworksFound,
                                    passiveScanFramesTotal = scanOutcome.partialResult?.totalFrames
                                        ?: st.runAllState.passiveScanFramesTotal,
                                ),
                            )
                        }
                        failSwitch(
                            message = if (scanOutcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else scanOutcome.message,
                            detail = critMsg,
                        )
                        failRunAll(12, "Passive Scan", critMsg)
                        return@launch
                    }
                }

                // ---------- STEP 13: ACTIVE SCAN (1 PROBE/CH) ----------
                updateStepStatus(13, StepRunStatus.RUNNING)
                val device13 = findTargetWifiUsbDevice()
                if (device13 == null) {
                    failSwitch("148F:7601 disconnected", "USB device detached before Step 13")
                    failRunAll(13, "Active Scan", "DEVICE_NOT_FOUND")
                    return@launch
                }
                if (!ensureDevicePermission(manager, device13, "148F:7601 Step 13")) {
                    failSwitch("USB permission denied", "Permission required for 148F:7601")
                    failRunAll(13, "Active Scan", "PERMISSION_DENIED")
                    return@launch
                }

                val summary13 = device13.toSummary(true)
                _uiState.update {
                    it.copy(
                        isRunningActiveScan = true,
                        activeScanRestoreFailed = false,
                        activeScanStatusNote = "Running Step 13 active scan (${Mt7601uActiveScanner.MAX_PROBES_PER_CHANNEL} probes/ch on 1..13)...",
                        phase = SwitchPhase.ScanningActive(summary13),
                    )
                }

                when (
                    val activeOutcome = Mt7601uActiveScanner.runActiveScan(
                        manager = manager,
                        device = device13,
                        eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                        onMacRestoreCriticalError = { critMsg ->
                            _uiState.update { st ->
                                st.copy(
                                    activeScanRestoreFailed = true,
                                    activeScanStatusNote = critMsg,
                                )
                            }
                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                        },
                    )
                ) {
                    is Mt7601uActiveScanner.ActiveScanOutcome.Completed -> {
                        val activeResult = activeOutcome.result
                        _uiState.update { st ->
                            val list = st.runAllState.stepStatuses.toMutableList()
                            list[12] = StepRunStatus.PASS
                            st.copy(
                                isRunningActiveScan = false,
                                activeScanRestoreFailed = false,
                                mt7601uActiveScanResult = activeResult,
                                scannedNetworks = WifiNetworkListMerger.merge(
                                    passiveResult = st.mt7601uPassiveScanResult,
                                    activeResult = activeResult,
                                    savedSsids = st.savedSsids,
                                ),
                                activeScanStatusNote = "${activeResult.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(activeResult.macSysCtrlFinal)} · ${activeResult.elapsedMs}ms",
                                phase = SwitchPhase.ActiveScanCompleted(summary13, activeResult),
                                runAllState = st.runAllState.copy(
                                    stepStatuses = list,
                                    activeScanRespondersFound = activeResult.responders.size,
                                    activeScanProbesSent = activeResult.probesSentTotal,
                                    activeScanResponsesReceived = activeResult.totalResponses,
                                ),
                            )
                        }
                    }

                    is Mt7601uActiveScanner.ActiveScanOutcome.FirmwareNotRunning -> {
                        val regHex = activeOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                        _uiState.update {
                            it.copy(
                                isRunningActiveScan = false,
                                activeScanStatusNote = msg,
                                firmwareState = it.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = activeOutcome.comReg0Value,
                                ),
                            )
                        }
                        failSwitch("COM_REG0 != 1", msg)
                        failRunAll(13, "Active Scan", "COM_REG0=$regHex")
                        return@launch
                    }

                    is Mt7601uActiveScanner.ActiveScanOutcome.FailFastError -> {
                        val critMsg = if (activeOutcome.restoreFailed) {
                            val macStr = activeOutcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${activeOutcome.detail}"
                        } else {
                            "${activeOutcome.stage}: ${activeOutcome.detail}"
                        }
                        _uiState.update { st ->
                            st.copy(
                                isRunningActiveScan = false,
                                activeScanRestoreFailed = activeOutcome.restoreFailed,
                                mt7601uActiveScanResult = activeOutcome.partialResult ?: st.mt7601uActiveScanResult,
                                activeScanStatusNote = critMsg,
                                runAllState = st.runAllState.copy(
                                    activeScanRespondersFound = activeOutcome.partialResult?.responders?.size
                                        ?: st.runAllState.activeScanRespondersFound,
                                    activeScanProbesSent = activeOutcome.partialResult?.probesSentTotal
                                        ?: st.runAllState.activeScanProbesSent,
                                    activeScanResponsesReceived = activeOutcome.partialResult?.totalResponses
                                        ?: st.runAllState.activeScanResponsesReceived,
                                ),
                            )
                        }
                        failSwitch(
                            message = if (activeOutcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else activeOutcome.message,
                            detail = critMsg,
                        )
                        failRunAll(13, "Active Scan", critMsg)
                        return@launch
                    }
                }

                // ---------- STEP 14: OPEN AUTH + ASSOC ("Tawhid") ----------
                updateStepStatus(14, StepRunStatus.RUNNING)
                val device14 = findTargetWifiUsbDevice()
                if (device14 == null) {
                    failSwitch("148F:7601 disconnected", "USB device detached before Step 14")
                    failRunAll(14, "Open Auth + Assoc", "DEVICE_NOT_FOUND")
                    return@launch
                }
                if (!ensureDevicePermission(manager, device14, "148F:7601 Step 14")) {
                    failSwitch("USB permission denied", "Permission required for 148F:7601")
                    failRunAll(14, "Open Auth + Assoc", "PERMISSION_DENIED")
                    return@launch
                }

                val summary14 = device14.toSummary(true)
                val targetSsid14 = _uiState.value.openAuthAssocTargetSsid
                _uiState.update {
                    it.copy(
                        isRunningOpenAuthAssoc = true,
                        openAuthAssocRestoreFailed = false,
                        openAuthAssocStatusNote = "Running Step 14 Open Auth + Assoc with \"${targetSsid14.trim()}\"...",
                        phase = SwitchPhase.RunningOpenAuthAssoc(summary14),
                    )
                }

                when (
                    val authOutcome = Mt7601uOpenAuthenticator.runOpenAuthAndAssoc(
                        manager = manager,
                        device = device14,
                        eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                        targetSsid = targetSsid14,
                        log = ::appendCompactDirect,
                        fullLog = ::appendFullOnly,
                        onMacRestoreCriticalError = { critMsg ->
                            _uiState.update { st ->
                                st.copy(
                                    openAuthAssocRestoreFailed = true,
                                    openAuthAssocStatusNote = critMsg,
                                )
                            }
                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                        },
                    )
                ) {
                    is Mt7601uOpenAuthenticator.OpenAuthAssocOutcome.Completed -> {
                        val authResult = authOutcome.result
                        val targetDesc = "${authResult.targetSsid} (${authResult.apBssid ?: "?"}, ch ${authResult.apChannel ?: "?"}, ${authResult.apRssiDbm ?: "?"} dBm)"
                        _uiState.update { st ->
                            val list = st.runAllState.stepStatuses.toMutableList()
                            list[13] = StepRunStatus.PASS
                            st.copy(
                                isRunningOpenAuthAssoc = false,
                                openAuthAssocRestoreFailed = false,
                                mt7601uOpenAuthAssocResult = authResult,
                                openAuthAssocStatusNote = "${authResult.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(authResult.macSysCtrlFinal)} · ${authResult.elapsedMs}ms",
                                phase = SwitchPhase.OpenAuthAssocCompleted(summary14, authResult),
                                runAllState = st.runAllState.copy(
                                    stepStatuses = list,
                                    openAuthAssocTargetSummary = targetDesc,
                                    openAuthStatusCode = authResult.authStatusCode,
                                    openAssocStatusCode = authResult.assocStatusCode,
                                    openAssocAid = authResult.assocAid,
                                ),
                            )
                        }

                        // ---------- STEP 15b, 15c, 16a, 16b+16c: WPA2 + ARP + DHCP + PING (ONLY IF PASSPHRASE ENTERED) ----------
                        val wpa2PassphraseNow = _uiState.value.wpa2Passphrase
                        var wpa2FinalTag = "SKIP (no passphrase)"
                        var step15cFinalTag = "SKIP (no passphrase)"
                        var step16aFinalTag = "SKIP (no passphrase)"
                        var step16bcFinalTag = "SKIP (no passphrase)"
                        if (wpa2PassphraseNow.isEmpty()) {
                            val skipMsg = "Step 15b, 15c, 16a & 16b+16c skipped: no WPA2 passphrase entered"
                            _uiState.update { st ->
                                st.copy(
                                    wpa2HandshakeStatusNote = skipMsg,
                                    wpa2CompleteStatusNote = skipMsg,
                                    dhcpStatusNote = skipMsg,
                                    dhcpPingStatusNote = skipMsg,
                                    runAllState = st.runAllState.copy(
                                        isRunning = false,
                                        currentStep = null,
                                        step15bStatus = StepRunStatus.SKIPPED,
                                        step15bNote = skipMsg,
                                        step15cStatus = StepRunStatus.SKIPPED,
                                        step15cNote = skipMsg,
                                        step16aStatus = StepRunStatus.SKIPPED,
                                        step16aNote = skipMsg,
                                        step16bcStatus = StepRunStatus.SKIPPED,
                                        step16bcNote = skipMsg,
                                        failedStep = null,
                                        failedStepName = null,
                                        failedSummary5Lines = null,
                                        completed = true,
                                        allPassed = true,
                                    ),
                                )
                            }
                            appendBothDirect(LogLevel.INFO, skipMsg, null)
                        } else {
                            updateStepStatus(15, StepRunStatus.RUNNING)
                            val device15b = findTargetWifiUsbDevice()
                            if (device15b == null) {
                                failSwitch("148F:7601 disconnected", "USB device detached before Step 15b")
                                failRunAll(15, "WPA2 Handshake (M1-M3)", "DEVICE_NOT_FOUND")
                                return@launch
                            }
                            if (!ensureDevicePermission(manager, device15b, "148F:7601 Step 15b")) {
                                failSwitch("USB permission denied", "Permission required for 148F:7601")
                                failRunAll(15, "WPA2 Handshake (M1-M3)", "PERMISSION_DENIED")
                                return@launch
                            }

                            val summary15b = device15b.toSummary(true)
                            val targetSsid15b = _uiState.value.openAuthAssocTargetSsid
                            _uiState.update {
                                it.copy(
                                    isRunningWpa2Handshake = true,
                                    wpa2HandshakeRestoreFailed = false,
                                    wpa2HandshakeStatusNote = "Running Step 15b WPA2 Handshake with \"${targetSsid15b.trim()}\"...",
                                    phase = SwitchPhase.RunningWpa2Handshake(summary15b),
                                )
                            }

                            when (
                                val wpa2Outcome = Mt7601uWpa2Authenticator.runWpa2Handshake(
                                    manager = manager,
                                    device = device15b,
                                    eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                                    targetSsid = targetSsid15b,
                                    passphrase = wpa2PassphraseNow,
                                    log = ::appendCompactDirect,
                                    fullLog = ::appendFullOnly,
                                    onMacRestoreCriticalError = { critMsg ->
                                        _uiState.update { st ->
                                            st.copy(
                                                wpa2HandshakeRestoreFailed = true,
                                                wpa2HandshakeStatusNote = critMsg,
                                            )
                                        }
                                        failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                                    },
                                )
                            ) {
                                is Mt7601uWpa2Authenticator.Wpa2HandshakeOutcome.Completed -> {
                                    val wpa2Res = wpa2Outcome.result
                                    wpa2FinalTag = "M3 MIC ${wpa2Res.m3MicStatus}"
                                    _uiState.update { st ->
                                        st.copy(
                                            isRunningWpa2Handshake = false,
                                            wpa2HandshakeRestoreFailed = false,
                                            mt7601uWpa2HandshakeResult = wpa2Res,
                                            wpa2HandshakeStatusNote = "${wpa2Res.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(wpa2Res.macSysCtrlFinal)} · ${wpa2Res.elapsedMs}ms",
                                            phase = SwitchPhase.Wpa2HandshakeCompleted(summary15b, wpa2Res),
                                            runAllState = st.runAllState.copy(
                                                step15bStatus = StepRunStatus.PASS,
                                                step15bNote = "M3 MIC ${wpa2Res.m3MicStatus}",
                                                wpa2M3MicStatus = wpa2Res.m3MicStatus,
                                            ),
                                        )
                                    }
                                }

                                is Mt7601uWpa2Authenticator.Wpa2HandshakeOutcome.FirmwareNotRunning -> {
                                    val regHex = wpa2Outcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                                    _uiState.update {
                                        it.copy(
                                            isRunningWpa2Handshake = false,
                                            wpa2HandshakeStatusNote = msg,
                                            firmwareState = it.firmwareState.copy(
                                                firmwareRunning = false,
                                                lastComReg0Value = wpa2Outcome.comReg0Value,
                                            ),
                                        )
                                    }
                                    failSwitch("COM_REG0 != 1", msg)
                                    failRunAll(15, "WPA2 Handshake (M1-M3)", "COM_REG0=$regHex")
                                    return@launch
                                }

                                is Mt7601uWpa2Authenticator.Wpa2HandshakeOutcome.FailFastError -> {
                                    val critMsg = if (wpa2Outcome.restoreFailed) {
                                        val macStr = wpa2Outcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                                        "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${wpa2Outcome.detail}"
                                    } else {
                                        "${wpa2Outcome.stage}: ${wpa2Outcome.detail}"
                                    }
                                    _uiState.update { st ->
                                        val partial = wpa2Outcome.partialResult
                                        st.copy(
                                            isRunningWpa2Handshake = false,
                                            wpa2HandshakeRestoreFailed = wpa2Outcome.restoreFailed,
                                            mt7601uWpa2HandshakeResult = partial ?: st.mt7601uWpa2HandshakeResult,
                                            wpa2HandshakeStatusNote = critMsg,
                                            runAllState = st.runAllState.copy(
                                                wpa2M3MicStatus = partial?.m3MicStatus ?: st.runAllState.wpa2M3MicStatus,
                                            ),
                                        )
                                    }
                                    failSwitch(
                                        message = if (wpa2Outcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else wpa2Outcome.message,
                                        detail = critMsg,
                                    )
                                    failRunAll(15, "WPA2 Handshake (M1-M3)", critMsg)
                                    return@launch
                                }
                            }

                            // ---------- STEP 15c: WPA2 FULL CONNECT (M4 + PTK/GTK + ARP PROBE) ----------
                            val routerIp15c = _uiState.value.wpa2RouterIp.trim()
                            val clientIp15c = _uiState.value.wpa2ClientIp.trim()
                            val clientIpBytes15c = Mt7601uWpa2CompleteFrames.parseIpv4Address(clientIp15c)
                            val invalidClientIp15c = clientIpBytes15c == null || Mt7601uWpa2CompleteFrames.isAllZeroIpv4(clientIpBytes15c)
                            if (Mt7601uWpa2CompleteFrames.parseIpv4Address(routerIp15c) == null || invalidClientIp15c) {
                                val skipMsg15c = if (invalidClientIp15c) {
                                    "Step 15c skipped: invalid/zero unused client IP \"$clientIp15c\""
                                } else {
                                    "Step 15c skipped: invalid router IP \"$routerIp15c\""
                                }
                                step15cFinalTag = if (invalidClientIp15c) "SKIP (invalid client IP)" else "SKIP (invalid router IP)"
                                _uiState.update { st ->
                                    st.copy(
                                        wpa2CompleteStatusNote = skipMsg15c,
                                        runAllState = st.runAllState.copy(
                                            step15cStatus = StepRunStatus.SKIPPED,
                                            step15cNote = skipMsg15c,
                                        ),
                                    )
                                }
                                appendBothDirect(LogLevel.WARN, skipMsg15c, null)
                            } else {
                                updateStepStatus(16, StepRunStatus.RUNNING)
                                val device15c = findTargetWifiUsbDevice()
                                if (device15c == null) {
                                    failSwitch("148F:7601 disconnected", "USB device detached before Step 15c")
                                    failRunAll(16, "WPA2 Connect + ARP", "DEVICE_NOT_FOUND")
                                    return@launch
                                }
                                if (!ensureDevicePermission(manager, device15c, "148F:7601 Step 15c")) {
                                    failSwitch("USB permission denied", "Permission required for 148F:7601")
                                    failRunAll(16, "WPA2 Connect + ARP", "PERMISSION_DENIED")
                                    return@launch
                                }

                                val summary15c = device15c.toSummary(true)
                                val targetSsid15c = _uiState.value.openAuthAssocTargetSsid
                                _uiState.update {
                                    it.copy(
                                        isRunningWpa2Complete = true,
                                        wpa2CompleteRestoreFailed = false,
                                        wpa2CompleteStatusNote = "Running Step 15c WPA2 Connect + ARP ($clientIp15c -> $routerIp15c)...",
                                        phase = SwitchPhase.RunningWpa2Complete(summary15c),
                                    )
                                }

                                when (
                                    val wpa2cOutcome = Mt7601uWpa2Connector.runWpa2Complete(
                                        manager = manager,
                                        device = device15c,
                                        eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                                        targetSsid = targetSsid15c,
                                        passphrase = wpa2PassphraseNow,
                                        routerIp = routerIp15c,
                                        clientIp = clientIp15c,
                                        log = ::appendCompactDirect,
                                        fullLog = ::appendFullOnly,
                                        onMacRestoreCriticalError = { critMsg ->
                                            _uiState.update { st ->
                                                st.copy(
                                                    wpa2CompleteRestoreFailed = true,
                                                    wpa2CompleteStatusNote = critMsg,
                                                )
                                            }
                                            failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                                        },
                                    )
                                ) {
                                    is Mt7601uWpa2Connector.Wpa2CompleteOutcome.Completed -> {
                                        val res15c = wpa2cOutcome.result
                                        val cat = res15c.arpOutcomeCategory.ifBlank {
                                            if (res15c.arpReplied) "decrypted reply OK" else "no RX data frames at all"
                                        }
                                        step15cFinalTag = "M4+Keys OK | $cat"
                                        _uiState.update { st ->
                                            st.copy(
                                                isRunningWpa2Complete = false,
                                                wpa2CompleteRestoreFailed = false,
                                                mt7601uWpa2CompleteResult = res15c,
                                                wpa2CompleteStatusNote = "${res15c.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(res15c.macSysCtrlFinal)} · ${res15c.elapsedMs}ms",
                                                phase = SwitchPhase.Wpa2CompleteCompleted(summary15c, res15c),
                                                runAllState = st.runAllState.copy(
                                                    step15cStatus = StepRunStatus.PASS,
                                                    step15cNote = step15cFinalTag,
                                                    wpa2CompleteSummary = step15cFinalTag,
                                                ),
                                            )
                                        }
                                    }

                                    is Mt7601uWpa2Connector.Wpa2CompleteOutcome.FirmwareNotRunning -> {
                                        val regHex = wpa2cOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                                        _uiState.update {
                                            it.copy(
                                                isRunningWpa2Complete = false,
                                                wpa2CompleteStatusNote = msg,
                                                firmwareState = it.firmwareState.copy(
                                                    firmwareRunning = false,
                                                    lastComReg0Value = wpa2cOutcome.comReg0Value,
                                                ),
                                            )
                                        }
                                        failSwitch("COM_REG0 != 1", msg)
                                        failRunAll(16, "WPA2 Connect + ARP", "COM_REG0=$regHex")
                                        return@launch
                                    }

                                    is Mt7601uWpa2Connector.Wpa2CompleteOutcome.FailFastError -> {
                                        val critMsg = if (wpa2cOutcome.restoreFailed) {
                                            val macStr = wpa2cOutcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${wpa2cOutcome.detail}"
                                        } else {
                                            "${wpa2cOutcome.stage}: ${wpa2cOutcome.detail}"
                                        }
                                        _uiState.update { st ->
                                            val partial = wpa2cOutcome.partialResult
                                            st.copy(
                                                isRunningWpa2Complete = false,
                                                wpa2CompleteRestoreFailed = wpa2cOutcome.restoreFailed,
                                                mt7601uWpa2CompleteResult = partial ?: st.mt7601uWpa2CompleteResult,
                                                wpa2CompleteStatusNote = critMsg,
                                            )
                                        }
                                        failSwitch(
                                            message = if (wpa2cOutcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else wpa2cOutcome.message,
                                            detail = critMsg,
                                        )
                                        failRunAll(16, "WPA2 Connect + ARP", critMsg)
                                        return@launch
                                    }
                                }
                            }

                            // ---------- STEP 16a: DHCP DISCOVER / OFFER ----------
                            updateStepStatus(17, StepRunStatus.RUNNING)
                            val device16a = findTargetWifiUsbDevice()
                            if (device16a == null) {
                                failSwitch("148F:7601 disconnected", "USB device detached before Step 16a")
                                failRunAll(17, "DHCP Discover / Offer", "DEVICE_NOT_FOUND")
                                return@launch
                            }
                            if (!ensureDevicePermission(manager, device16a, "148F:7601 Step 16a")) {
                                failSwitch("USB permission denied", "Permission required for 148F:7601")
                                failRunAll(17, "DHCP Discover / Offer", "PERMISSION_DENIED")
                                return@launch
                            }

                            val summary16a = device16a.toSummary(true)
                            val targetSsid16a = _uiState.value.openAuthAssocTargetSsid
                            _uiState.update {
                                it.copy(
                                    isRunningDhcpDiscover = true,
                                    dhcpRestoreFailed = false,
                                    dhcpStatusNote = "Running Step 16a DHCP Discover / Offer on \"${targetSsid16a.trim()}\"...",
                                    phase = SwitchPhase.RunningDhcpDiscover(summary16a),
                                )
                            }

                            when (
                                val dhcpOutcome = Mt7601uDhcpClient.runDhcpDiscover(
                                    manager = manager,
                                    device = device16a,
                                    eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                                    targetSsid = targetSsid16a,
                                    passphrase = wpa2PassphraseNow,
                                    log = ::appendCompactDirect,
                                    fullLog = ::appendFullOnly,
                                    onMacRestoreCriticalError = { critMsg ->
                                        _uiState.update { st ->
                                            st.copy(
                                                dhcpRestoreFailed = true,
                                                dhcpStatusNote = critMsg,
                                            )
                                        }
                                        failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                                    },
                                )
                            ) {
                                is Mt7601uDhcpClient.DhcpDiscoverOutcome.Completed -> {
                                    val res16a = dhcpOutcome.result
                                    val ipPart = res16a.offeredIp?.let { " ($it)" } ?: ""
                                    step16aFinalTag = "${res16a.outcomeCategory}$ipPart"
                                    _uiState.update { st ->
                                        st.copy(
                                            isRunningDhcpDiscover = false,
                                            dhcpRestoreFailed = false,
                                            mt7601uDhcpResult = res16a,
                                            dhcpStatusNote = "${res16a.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(res16a.macSysCtrlFinal)} · ${res16a.elapsedMs}ms",
                                            phase = SwitchPhase.DhcpDiscoverCompleted(summary16a, res16a),
                                            runAllState = st.runAllState.copy(
                                                step16aStatus = StepRunStatus.PASS,
                                                step16aNote = step16aFinalTag,
                                                dhcpSummary = step16aFinalTag,
                                            ),
                                        )
                                    }
                                }

                                is Mt7601uDhcpClient.DhcpDiscoverOutcome.FirmwareNotRunning -> {
                                    val regHex = dhcpOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                                    _uiState.update {
                                        it.copy(
                                            isRunningDhcpDiscover = false,
                                            dhcpStatusNote = msg,
                                            firmwareState = it.firmwareState.copy(
                                                firmwareRunning = false,
                                                lastComReg0Value = dhcpOutcome.comReg0Value,
                                            ),
                                        )
                                    }
                                    failSwitch("COM_REG0 != 1", msg)
                                    failRunAll(17, "DHCP Discover / Offer", "COM_REG0=$regHex")
                                    return@launch
                                }

                                is Mt7601uDhcpClient.DhcpDiscoverOutcome.FailFastError -> {
                                    val critMsg = if (dhcpOutcome.restoreFailed) {
                                        val macStr = dhcpOutcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                                        "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${dhcpOutcome.detail}"
                                    } else {
                                        "${dhcpOutcome.stage}: ${dhcpOutcome.detail}"
                                    }
                                    _uiState.update { st ->
                                        val partial = dhcpOutcome.partialResult
                                        st.copy(
                                            isRunningDhcpDiscover = false,
                                            dhcpRestoreFailed = dhcpOutcome.restoreFailed,
                                            mt7601uDhcpResult = partial ?: st.mt7601uDhcpResult,
                                            dhcpStatusNote = critMsg,
                                        )
                                    }
                                    failSwitch(
                                        message = if (dhcpOutcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else dhcpOutcome.message,
                                        detail = critMsg,
                                    )
                                    failRunAll(17, "DHCP Discover / Offer", critMsg)
                                    return@launch
                                }
                            }

                            // ---------- STEP 16b+16c: DHCP LEASE + ARP + PING (LAST IN RUN ALL) ----------
                            updateStepStatus(18, StepRunStatus.RUNNING)
                            val device16bc = findTargetWifiUsbDevice()
                            if (device16bc == null) {
                                failSwitch("148F:7601 disconnected", "USB device detached before Step 16b+16c")
                                failRunAll(18, "DHCP Lease + Ping", "DEVICE_NOT_FOUND")
                                return@launch
                            }
                            if (!ensureDevicePermission(manager, device16bc, "148F:7601 Step 16b+16c")) {
                                failSwitch("USB permission denied", "Permission required for 148F:7601")
                                failRunAll(18, "DHCP Lease + Ping", "PERMISSION_DENIED")
                                return@launch
                            }

                            val summary16bc = device16bc.toSummary(true)
                            val targetSsid16bc = _uiState.value.openAuthAssocTargetSsid
                            _uiState.update {
                                it.copy(
                                    isRunningDhcpPing = true,
                                    dhcpPingRestoreFailed = false,
                                    dhcpPingStatusNote = "Running Step 16b+16c DHCP Lease + Ping on \"${targetSsid16bc.trim()}\"...",
                                    phase = SwitchPhase.RunningDhcpPing(summary16bc),
                                )
                            }

                            when (
                                val pingOutcome = Mt7601uDhcpPingClient.runDhcpAndPing(
                                    manager = manager,
                                    device = device16bc,
                                    eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                                    targetSsid = targetSsid16bc,
                                    passphrase = wpa2PassphraseNow,
                                    log = ::appendCompactDirect,
                                    fullLog = ::appendFullOnly,
                                    onMacRestoreCriticalError = { critMsg ->
                                        _uiState.update { st ->
                                            st.copy(
                                                dhcpPingRestoreFailed = true,
                                                dhcpPingStatusNote = critMsg,
                                            )
                                        }
                                        failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                                    },
                                )
                            ) {
                                is Mt7601uDhcpPingClient.DhcpPingOutcome.Completed -> {
                                    val res16bc = pingOutcome.result
                                    step16bcFinalTag = when {
                                        res16bc.dhcpAcked ->
                                            "ACK ${res16bc.leasedIp ?: "N/A"} | Router ${res16bc.routerPingReplies}/${res16bc.routerPingSent} | 8.8.8.8 ${res16bc.publicPingReplies}/${res16bc.publicPingSent}"
                                        res16bc.dhcpNakReceived -> "NAK (${res16bc.nakMessage ?: "rejected"})"
                                        res16bc.offerReceived -> "Offer ${res16bc.offeredIp ?: "?"} / no ACK"
                                        else -> "no Offer"
                                    }
                                    _uiState.update { st ->
                                        st.copy(
                                            isRunningDhcpPing = false,
                                            dhcpPingRestoreFailed = false,
                                            mt7601uDhcpPingResult = res16bc,
                                            dhcpPingStatusNote = "${res16bc.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(res16bc.macSysCtrlFinal)} · ${res16bc.elapsedMs}ms",
                                            phase = SwitchPhase.DhcpPingCompleted(summary16bc, res16bc),
                                            runAllState = st.runAllState.copy(
                                                isRunning = false,
                                                currentStep = null,
                                                step16bcStatus = StepRunStatus.PASS,
                                                step16bcNote = step16bcFinalTag,
                                                dhcpPingSummary = step16bcFinalTag,
                                                failedStep = null,
                                                failedStepName = null,
                                                failedSummary5Lines = null,
                                                completed = true,
                                                allPassed = true,
                                            ),
                                        )
                                    }
                                }

                                is Mt7601uDhcpPingClient.DhcpPingOutcome.FirmwareNotRunning -> {
                                    val regHex = pingOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                                    val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                                    _uiState.update {
                                        it.copy(
                                            isRunningDhcpPing = false,
                                            dhcpPingStatusNote = msg,
                                            firmwareState = it.firmwareState.copy(
                                                firmwareRunning = false,
                                                lastComReg0Value = pingOutcome.comReg0Value,
                                            ),
                                        )
                                    }
                                    failSwitch("COM_REG0 != 1", msg)
                                    failRunAll(18, "DHCP Lease + Ping", "COM_REG0=$regHex")
                                    return@launch
                                }

                                is Mt7601uDhcpPingClient.DhcpPingOutcome.FailFastError -> {
                                    val critMsg = if (pingOutcome.restoreFailed) {
                                        val macStr = pingOutcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                                        "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${pingOutcome.detail}"
                                    } else {
                                        "${pingOutcome.stage}: ${pingOutcome.detail}"
                                    }
                                    _uiState.update { st ->
                                        val partial = pingOutcome.partialResult
                                        st.copy(
                                            isRunningDhcpPing = false,
                                            dhcpPingRestoreFailed = pingOutcome.restoreFailed,
                                            mt7601uDhcpPingResult = partial ?: st.mt7601uDhcpPingResult,
                                            dhcpPingStatusNote = critMsg,
                                        )
                                    }
                                    failSwitch(
                                        message = if (pingOutcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else pingOutcome.message,
                                        detail = critMsg,
                                    )
                                    failRunAll(18, "DHCP Lease + Ping", critMsg)
                                    return@launch
                                }
                            }
                        }

                        val finalMac = _uiState.value.runAllState.macAddress ?: "N/A"
                        val finalMode = _uiState.value.runAllState.bbpModeUsed ?: "serial"
                        val bbpWritten = _uiState.value.runAllState.bbpRegsWritten ?: 0
                        val bbpDiff = _uiState.value.runAllState.bbpMismatchesCount ?: 0
                        val rfWritten = _uiState.value.runAllState.rfRegsWritten ?: 0
                        val rfDiff = _uiState.value.runAllState.rfMismatchesCount ?: 0
                        val calDone = _uiState.value.runAllState.calItemsDone ?: Mt7601uCalibrator.TOTAL_ACTIVE_ITEMS
                        val pollsE = _uiState.value.runAllState.rxdcPollsE ?: 0
                        val pollsK = _uiState.value.runAllState.rxdcPollsK ?: 0
                        val passiveNets = _uiState.value.runAllState.passiveScanNetworksFound ?: 0
                        val passiveFrames = _uiState.value.runAllState.passiveScanFramesTotal ?: 0
                        val activeResps = _uiState.value.runAllState.activeScanRespondersFound ?: 0
                        val activeProbes = _uiState.value.runAllState.activeScanProbesSent ?: 0
                        val activeRx = _uiState.value.runAllState.activeScanResponsesReceived ?: 0
                        val bbpR0Byte = _uiState.value.runAllState.bbpR0Byte ?: authResult.bbpVersionByte
                        appendBothDirect(
                            LogLevel.SUCCESS,
                            "RUN ALL COMPLETE: Steps 1-14 PASS | MAC=$finalMac | BBP R0=0x%02X ($finalMode) | BBP=${bbpWritten}w (${bbpDiff} diff) | RF=${rfWritten}w (${rfDiff} diff) | Cal=$calDone/${Mt7601uCalibrator.TOTAL_ACTIVE_ITEMS} | RXDC=e:${pollsE}p,k:${pollsK}p | Passive=${passiveNets}n/${passiveFrames}f | Active=${activeResps}u (${activeProbes}tx/${activeRx}r) | AuthAssoc=auth=${authResult.authStatusCode},assoc=${authResult.assocStatusCode},AID=${authResult.assocAid} | Step15b=$wpa2FinalTag | Step15c=$step15cFinalTag | Step16a=$step16aFinalTag | Step16bc=$step16bcFinalTag".format(
                                bbpR0Byte,
                            ),
                            "MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(authResult.macSysCtrlFinal)} · RUN ALL finished cleanly; chip left powered on if Step 15c/16a/16b+16c ran.",
                        )
                    }

                    is Mt7601uOpenAuthenticator.OpenAuthAssocOutcome.FirmwareNotRunning -> {
                        val regHex = authOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        val msg = "Firmware is not running (MT_MCU_COM_REG0=$regHex != 1)."
                        _uiState.update {
                            it.copy(
                                isRunningOpenAuthAssoc = false,
                                openAuthAssocStatusNote = msg,
                                firmwareState = it.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = authOutcome.comReg0Value,
                                ),
                            )
                        }
                        failSwitch("COM_REG0 != 1", msg)
                        failRunAll(14, "Open Auth + Assoc", "COM_REG0=$regHex")
                        return@launch
                    }

                    is Mt7601uOpenAuthenticator.OpenAuthAssocOutcome.FailFastError -> {
                        val critMsg = if (authOutcome.restoreFailed) {
                            val macStr = authOutcome.macSysCtrlFinal?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "unknown"
                            "CRITICAL: MT_MAC_SYS_CTRL restore check failed ($macStr != 0x00000000). ${authOutcome.detail}"
                        } else {
                            "${authOutcome.stage}: ${authOutcome.detail}"
                        }
                        _uiState.update { st ->
                            val partial = authOutcome.partialResult
                            st.copy(
                                isRunningOpenAuthAssoc = false,
                                openAuthAssocRestoreFailed = authOutcome.restoreFailed,
                                mt7601uOpenAuthAssocResult = partial ?: st.mt7601uOpenAuthAssocResult,
                                openAuthAssocStatusNote = critMsg,
                                runAllState = st.runAllState.copy(
                                    openAuthStatusCode = partial?.authStatusCode ?: st.runAllState.openAuthStatusCode,
                                    openAssocStatusCode = partial?.assocStatusCode ?: st.runAllState.openAssocStatusCode,
                                    openAssocAid = partial?.assocAid ?: st.runAllState.openAssocAid,
                                ),
                            )
                        }
                        failSwitch(
                            message = if (authOutcome.restoreFailed) "CRITICAL: MAC_SYS_CTRL != 0x00000000" else authOutcome.message,
                            detail = critMsg,
                        )
                        failRunAll(14, "Open Auth + Assoc", critMsg)
                        return@launch
                    }
                }
            } catch (ce: CancellationException) {
                _uiState.update {
                    it.copy(
                        isRunningRxdcCal = false,
                        isRunningPassiveScan = false,
                        isRunningActiveScan = false,
                        isRunningOpenAuthAssoc = false,
                        isRunningWpa2Handshake = false,
                        isRunningWpa2Complete = false,
                        isRunningDhcpDiscover = false,
                        isRunningDhcpPing = false,
                        rxdcCalStatusNote = "Cancelled during RUN ALL (MAC_SYS_CTRL restored to 0x00000000).",
                        runAllState = it.runAllState.copy(isRunning = false),
                    )
                }
                throw ce
            }
        }
    }

    private suspend fun ensureDevicePermission(
        manager: UsbManager,
        device: UsbDevice,
        label: String,
    ): Boolean {
        if (manager.hasPermission(device)) return true
        appendLog(LogLevel.STEP, "Requesting USB Host permission for $label...")
        val deferred = CompletableDeferred<Boolean>()
        pendingPermissionDeferred?.cancel()
        pendingPermissionDeferred = deferred
        _uiState.update { it.copy(phase = SwitchPhase.RequestingPermission) }

        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val intent = Intent(ACTION_USB_PERMISSION).apply {
            setPackage(appContext.packageName)
        }
        val pendingIntent = PendingIntent.getBroadcast(appContext, 0, intent, flags)
        manager.requestPermission(device, pendingIntent)

        val granted = withTimeoutOrNull(60_000L) {
            deferred.await()
        } ?: false
        if (pendingPermissionDeferred === deferred) {
            pendingPermissionDeferred = null
        }
        return granted
    }

    private suspend fun sendScsiBotSwitchAndCheckCsw(
        manager: UsbManager,
        device: UsbDevice,
        payload: ByteArray,
    ): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        var connection: UsbDeviceConnection? = null
        var claimedInterface: UsbInterface? = null
        try {
            if (device.interfaceCount == 0) {
                return@withContext false to "Device reports 0 interfaces"
            }
            val intf0 = device.getInterface(0)
            val (epOut, epIn) = resolveEndpoints(intf0)
            if (epOut == null || epIn == null) {
                return@withContext false to "Required bulk endpoints missing on interface 0"
            }
            connection = manager.openDevice(device)
                ?: return@withContext false to "openDevice() returned null"
            if (!connection.claimInterface(intf0, true)) {
                return@withContext false to "claimInterface(0, force=true) returned false"
            }
            claimedInterface = intf0

            val cbwDesc = ScsiBotProtocol.describeCbwIfValid(payload)
            appendLog(
                LogLevel.TX,
                "Step 1 Bulk OUT ep 0x%02X (${payload.size} bytes)".format(epOut.address),
                buildString {
                    if (cbwDesc != null) appendLine(cbwDesc)
                    append(ScsiBotProtocol.formatHex(payload))
                },
            )

            val outResult = connection.bulkTransfer(
                epOut,
                payload,
                payload.size,
                UsbTargetConstants.USB_BULK_TIMEOUT_MS,
            )
            if (outResult < 0 || outResult != payload.size) {
                return@withContext false to "bulkTransfer OUT failed (ret=$outResult, expected=${payload.size})"
            }

            val rxSize = epIn.maxPacketSize.coerceAtLeast(512)
            val rxBuffer = ByteArray(rxSize)
            val inResult = connection.bulkTransfer(
                epIn,
                rxBuffer,
                rxBuffer.size,
                UsbTargetConstants.USB_BULK_TIMEOUT_MS,
            )
            if (inResult < 0) {
                delay(400L)
                val detachedNow = findTargetMassStorageUsbDevice() == null || findTargetWifiUsbDevice() != null
                if (detachedNow) {
                    appendLog(
                        LogLevel.INFO,
                        "148F:2878 disconnected immediately after OUT (ret=$inResult) to re-enumerate",
                    )
                    return@withContext true to "DETACHED_AFTER_OUT"
                }
                return@withContext false to "bulkTransfer IN (CSW) failed (ret=$inResult)"
            }

            val rxSlice = rxBuffer.copyOfRange(0, inResult)
            val csw = ScsiBotProtocol.parseCsw(rxBuffer, inResult)
            if (csw != null) {
                appendLog(
                    if (csw.isSuccess) LogLevel.RX else LogLevel.WARN,
                    "Step 1 CSW RX ($inResult bytes): ${csw.statusLabel}",
                    "Sig=0x%08X (%s), Tag=0x%08X, Residue=%d\nRaw: %s".format(
                        csw.signature,
                        if (csw.isSignatureValid) "valid USBS" else "INVALID sig!",
                        csw.tag,
                        csw.dataResidue,
                        ScsiBotProtocol.formatHex(rxSlice),
                    ),
                )
                return@withContext if (csw.isSuccess) {
                    true to "CSW=0x00"
                } else {
                    false to "SCSI command rejected: ${csw.statusLabel}"
                }
            }
            false to "Malformed or short CSW ($inResult bytes)"
        } catch (e: Exception) {
            false to "USB switch exception: ${e.message ?: e::class.java.simpleName}"
        } finally {
            if (connection != null && claimedInterface != null) {
                runCatching { connection.releaseInterface(claimedInterface) }
            }
            runCatching { connection?.close() }
        }
    }

    // ==================== QUICK CONNECT (SCAN, CREDENTIALS, SESSION + VPN) ====================

    fun selectScannedNetwork(network: ScannedWifiNetwork) {
        val current = _uiState.value
        val isHidden = network.ssid == "<hidden>"
        val cleanSsid = if (isHidden) "" else network.ssid
        val savedPass = if (network.isSecured && current.savePassphraseEncrypted && cleanSsid.isNotEmpty()) {
            PassphraseKeystore.getSavedPassphrase(appContext, cleanSsid)
        } else {
            null
        }
        if (current.savePassphraseEncrypted && cleanSsid.isNotEmpty()) {
            PassphraseKeystore.saveLastSelectedSsid(appContext, cleanSsid)
        }

        _uiState.update {
            it.copy(
                openAuthAssocTargetSsid = cleanSsid,
                selectedNetworkBssid = network.bssid,
                selectedNetworkIsSecured = network.isSecured,
                wpa2Passphrase = if (network.isSecured) savedPass.orEmpty() else "",
                passwordPromptNetwork = null,
                quickConnectStatus = if (it.quickConnectStatus is QuickConnectStatus.Failed) {
                    QuickConnectStatus.Idle
                } else {
                    it.quickConnectStatus
                },
            )
        }
    }

    fun openPasswordPromptForSelected() {
        val current = _uiState.value
        val matched = current.scannedNetworks.firstOrNull {
            (current.selectedNetworkBssid != null && it.bssid == current.selectedNetworkBssid) ||
                it.ssid == current.openAuthAssocTargetSsid.trim()
        } ?: ScannedWifiNetwork(
            ssid = current.openAuthAssocTargetSsid.trim(),
            bssid = current.selectedNetworkBssid ?: "",
            channel = 1,
            rssiDbm = -50,
            isSecured = current.selectedNetworkIsSecured ?: true,
            hasSavedPassword = current.savedSsids.contains(current.openAuthAssocTargetSsid.trim()),
        )
        _uiState.update { it.copy(passwordPromptNetwork = matched) }
    }

    fun dismissPasswordPrompt() {
        _uiState.update { it.copy(passwordPromptNetwork = null) }
    }

    fun submitPasswordPrompt(
        ssid: String,
        passphrase: String,
        remember: Boolean,
        autoConnect: Boolean = true,
    ) {
        val cleanSsid = ssid.trim()
        PassphraseKeystore.setRememberEnabled(appContext, remember)
        val hasSaved = if (remember && passphrase.isNotEmpty()) {
            PassphraseKeystore.saveEncrypted(appContext, passphrase)
            if (cleanSsid.isNotEmpty()) {
                PassphraseKeystore.saveNetworkCredentials(appContext, cleanSsid, passphrase)
            }
            PassphraseKeystore.hasSavedPassphrase(appContext)
        } else {
            false
        }
        val updatedSavedSsids = if (remember) PassphraseKeystore.getSavedSsids(appContext) else emptySet()
        _uiState.update {
            it.copy(
                openAuthAssocTargetSsid = cleanSsid,
                wpa2Passphrase = passphrase,
                savePassphraseEncrypted = remember,
                hasSavedEncryptedPassphrase = hasSaved,
                savedSsids = updatedSavedSsids,
                selectedNetworkIsSecured = passphrase.isNotEmpty(),
                passwordPromptNetwork = null,
                scannedNetworks = WifiNetworkListMerger.merge(
                    passiveResult = it.mt7601uPassiveScanResult,
                    activeResult = it.mt7601uActiveScanResult,
                    savedSsids = updatedSavedSsids,
                ),
            )
        }
        if (autoConnect) {
            connectFullSequence()
        }
    }

    fun reportQuickConnectFailure(reason: String) {
        recordFailureDiagnostic(
            failingItem = "Wi-Fi Connect / VPN",
            errorText = reason,
        )
        _uiState.update {
            it.copy(
                isQuickScanOrConnectRunning = false,
                quickConnectStatus = QuickConnectStatus.Failed(reason),
            )
        }
    }

    @Volatile
    private var lastBringupAction: String? = null

    @Volatile
    private var adapterInitializedThisSession: Boolean = false

    @Volatile
    private var initializedUsbDeviceName: String? = null

    fun dismissBringupOverlay() {
        _uiState.update { it.copy(bringupOverlay = BringupOverlayState()) }
    }

    fun retryBringupOverlay() {
        val action = lastBringupAction
        dismissBringupOverlay()
        when (action) {
            "one_tap" -> oneTapReady()
            "scan" -> scanWifiNetworks()
            "connect" -> connectFullSequence()
            else -> oneTapReady()
        }
    }

    fun oneTapReady() {
        scanWifiNetworksInternal(
            isOneTap = true,
            overlayTitle = "One Tap Ready (Steps 1–11)",
        )
    }

    fun scanWifiNetworks() {
        scanWifiNetworksInternal(
            isOneTap = false,
            overlayTitle = "Initializing Adapter for Wi-Fi Scan",
        )
    }

    private fun scanWifiNetworksInternal(
        isOneTap: Boolean,
        overlayTitle: String,
    ) {
        val current = _uiState.value
        if (current.isQuickScanOrConnectRunning ||
            supervisorJob?.isActive == true ||
            awaitingUsbReplugResume ||
            current.sessionSnapshot.state != SessionConnectionState.IDLE ||
            Mt7601uSessionController.isActive() ||
            current.runAllState.isRunning ||
            current.isRunningPassiveScan ||
            current.isRunningActiveScan
        ) {
            appendLog(LogLevel.WARN, "Another Wi-Fi or USB operation is already running.")
            return
        }

        lastBringupAction = if (isOneTap) "one_tap" else "scan"
        quickConnectJob?.cancel()
        quickConnectJob = viewModelScope.launch {
            quickConnectOwnsFlow = true
            _uiState.update {
                it.copy(
                    isQuickScanOrConnectRunning = true,
                    quickConnectStatus = QuickConnectStatus.Scanning(
                        if (isOneTap) "Running One Tap Ready (Steps 1–11)..." else "Checking USB adapter...",
                    ),
                )
            }
            try {
                val initResult = ensureAdapterInitializedForRadio(
                    showOverlay = true,
                    overlayTitle = overlayTitle,
                ) { stage ->
                    _uiState.update { st ->
                        st.copy(quickConnectStatus = QuickConnectStatus.Scanning(stage))
                    }
                }
                val device = initResult.getOrElse { err ->
                    val reason = err.message ?: "Adapter initialization failed"
                    _uiState.update { st ->
                        st.copy(quickConnectStatus = QuickConnectStatus.Failed(reason))
                    }
                    return@launch
                }

                val manager = usbManager ?: run {
                    _uiState.update { st ->
                        st.copy(quickConnectStatus = QuickConnectStatus.Failed("UsbManager unavailable"))
                    }
                    return@launch
                }

                val summary = device.toSummary(true)
                var passiveOk = false
                var passiveErr: String? = null

                _uiState.update { st ->
                    st.copy(
                        isRunningPassiveScan = true,
                        passiveScanRestoreFailed = false,
                        passiveScanStatusNote = "Running Step 12 passive scan (ch 1..13; listen-only, NO TX)...",
                        phase = SwitchPhase.ScanningPassive(summary),
                        quickConnectStatus = QuickConnectStatus.Scanning("Scanning channels 1..13 (Passive)..."),
                    )
                }
                appendBothDirect(
                    LogLevel.STEP,
                    "Step 12: Passive Scan (RX-only ch 1..13; EP 0x84; NO TX)",
                    null,
                )

                val passiveOutcome = Mt7601uPassiveScanner.runPassiveScan(
                    manager = manager,
                    device = device,
                    eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                    onMacRestoreCriticalError = { critMsg ->
                        _uiState.update { st ->
                            st.copy(
                                passiveScanRestoreFailed = true,
                                passiveScanStatusNote = critMsg,
                            )
                        }
                        failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                    },
                )
                when (passiveOutcome) {
                    is Mt7601uPassiveScanner.PassiveScanOutcome.Completed -> {
                        passiveOk = true
                        val result = passiveOutcome.result
                        result.detachWarning?.let { appendLog(LogLevel.WARN, it) }
                        _uiState.update { st ->
                            st.copy(
                                isRunningPassiveScan = false,
                                passiveScanRestoreFailed = false,
                                mt7601uPassiveScanResult = result,
                                scannedNetworks = WifiNetworkListMerger.merge(
                                    passiveResult = result,
                                    activeResult = st.mt7601uActiveScanResult,
                                    savedSsids = st.savedSsids,
                                ),
                                passiveScanStatusNote = "${result.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)} · ${result.elapsedMs}ms",
                                phase = SwitchPhase.PassiveScanCompleted(summary, result),
                            )
                        }
                    }

                    is Mt7601uPassiveScanner.PassiveScanOutcome.FirmwareNotRunning -> {
                        val regHex = passiveOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        passiveErr = "Firmware not running (COM_REG0=$regHex)"
                        _uiState.update { st ->
                            st.copy(
                                isRunningPassiveScan = false,
                                passiveScanStatusNote = passiveErr,
                                firmwareState = st.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = passiveOutcome.comReg0Value,
                                ),
                            )
                        }
                    }

                    is Mt7601uPassiveScanner.PassiveScanOutcome.FailFastError -> {
                        passiveErr = "${passiveOutcome.stage}: ${passiveOutcome.detail}"
                        _uiState.update { st ->
                            st.copy(
                                isRunningPassiveScan = false,
                                passiveScanRestoreFailed = passiveOutcome.restoreFailed,
                                mt7601uPassiveScanResult = passiveOutcome.partialResult ?: st.mt7601uPassiveScanResult,
                                passiveScanStatusNote = passiveErr,
                            )
                        }
                    }
                }

                // Run Step 13 Active Scan as well so Probe Responses / hidden SSIDs populate cleanly
                var activeOk = false
                var activeErr: String? = null
                val devActive = findTargetWifiUsbDevice() ?: device
                _uiState.update { st ->
                    st.copy(
                        isRunningActiveScan = true,
                        activeScanRestoreFailed = false,
                        activeScanStatusNote = "Running Step 13 active scan (${Mt7601uActiveScanner.MAX_PROBES_PER_CHANNEL} probes/ch on 1..13)...",
                        phase = SwitchPhase.ScanningActive(summary),
                        quickConnectStatus = QuickConnectStatus.Scanning("Scanning channels 1..13 (Active probes)..."),
                    )
                }
                appendBothDirect(
                    LogLevel.STEP,
                    "Step 13: Active Scan (${Mt7601uActiveScanner.MAX_PROBES_PER_CHANNEL} Probe Req/ch 1..13 -> ${Mt7601uActiveScanner.MAX_PROBES_TOTAL} total max; out_eps[4]; EP 0x84 RX)",
                    null,
                )

                val activeOutcome = Mt7601uActiveScanner.runActiveScan(
                    manager = manager,
                    device = devActive,
                    eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                    onMacRestoreCriticalError = { critMsg ->
                        _uiState.update { st ->
                            st.copy(
                                activeScanRestoreFailed = true,
                                activeScanStatusNote = critMsg,
                            )
                        }
                        failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                    },
                )
                when (activeOutcome) {
                    is Mt7601uActiveScanner.ActiveScanOutcome.Completed -> {
                        activeOk = true
                        val result = activeOutcome.result
                        result.detachWarning?.let { appendLog(LogLevel.WARN, it) }
                        _uiState.update { st ->
                            st.copy(
                                isRunningActiveScan = false,
                                activeScanRestoreFailed = false,
                                mt7601uActiveScanResult = result,
                                scannedNetworks = WifiNetworkListMerger.merge(
                                    passiveResult = st.mt7601uPassiveScanResult,
                                    activeResult = result,
                                    savedSsids = st.savedSsids,
                                ),
                                activeScanStatusNote = "${result.summaryHeadline} · MAC_SYS_CTRL=${Mt7601uProtocol.formatU32Hex(result.macSysCtrlFinal)} · ${result.elapsedMs}ms",
                                phase = SwitchPhase.ActiveScanCompleted(summary, result),
                            )
                        }
                    }

                    is Mt7601uActiveScanner.ActiveScanOutcome.FirmwareNotRunning -> {
                        val regHex = activeOutcome.comReg0Value?.let { Mt7601uProtocol.formatU32Hex(it) } ?: "N/A"
                        activeErr = "Firmware not running (COM_REG0=$regHex)"
                        _uiState.update { st ->
                            st.copy(
                                isRunningActiveScan = false,
                                activeScanStatusNote = activeErr,
                                firmwareState = st.firmwareState.copy(
                                    firmwareRunning = false,
                                    lastComReg0Value = activeOutcome.comReg0Value,
                                ),
                            )
                        }
                    }

                    is Mt7601uActiveScanner.ActiveScanOutcome.FailFastError -> {
                        activeErr = "${activeOutcome.stage}: ${activeOutcome.detail}"
                        _uiState.update { st ->
                            st.copy(
                                isRunningActiveScan = false,
                                activeScanRestoreFailed = activeOutcome.restoreFailed,
                                mt7601uActiveScanResult = activeOutcome.partialResult ?: st.mt7601uActiveScanResult,
                                activeScanStatusNote = activeErr,
                            )
                        }
                    }
                }

                if (!passiveOk && !activeOk) {
                    val reason = passiveErr ?: activeErr ?: "Scan failed"
                    _uiState.update { st ->
                        st.copy(quickConnectStatus = QuickConnectStatus.Failed(reason))
                    }
                    failSwitch("Wi-Fi scan failed", reason)
                } else {
                    val mergedNow = _uiState.value.scannedNetworks
                    if (mergedNow.isNotEmpty()) {
                        withContext(Dispatchers.IO) {
                            ScanResultCache.save(appContext, mergedNow)
                        }
                    }
                    _uiState.update { st ->
                        st.copy(
                            quickConnectStatus = QuickConnectStatus.Idle,
                            showRestartScanHint = false,
                            hasCachedScanResults = mergedNow.isNotEmpty(),
                        )
                    }
                }
            } catch (ce: CancellationException) {
                _uiState.update { st ->
                    st.copy(
                        isRunningPassiveScan = false,
                        isRunningActiveScan = false,
                        quickConnectStatus = QuickConnectStatus.Idle,
                    )
                }
                throw ce
            } finally {
                quickConnectOwnsFlow = false
                _uiState.update { st ->
                    st.copy(
                        isRunningPassiveScan = false,
                        isRunningActiveScan = false,
                        isQuickScanOrConnectRunning = false,
                    )
                }
            }
        }
    }

    fun connectFullSequence() {
        val currentState = _uiState.value
        if (currentState.isQuickScanOrConnectRunning ||
            supervisorJob?.isActive == true ||
            awaitingUsbReplugResume ||
            currentState.sessionSnapshot.state != SessionConnectionState.IDLE ||
            Mt7601uSessionController.isActive() ||
            Mt7601uVpnController.isActive() ||
            currentState.runAllState.isRunning ||
            currentState.isRunningDhcpPing ||
            currentState.isRunningDhcpDiscover ||
            currentState.isRunningWpa2Complete ||
            currentState.isRunningWpa2Handshake ||
            currentState.isRunningOpenAuthAssoc ||
            currentState.isRunningActiveScan ||
            currentState.isRunningPassiveScan
        ) {
            appendLog(LogLevel.WARN, "Another USB or network operation is already active.")
            return
        }

        val targetSsid = currentState.openAuthAssocTargetSsid
        val trimmedTarget = targetSsid.trim()
        if (trimmedTarget.isEmpty()) {
            reportQuickConnectFailure("Select or enter a Wi-Fi network first.")
            return
        }

        val matchedNetwork = currentState.scannedNetworks.firstOrNull {
            (currentState.selectedNetworkBssid != null && it.bssid == currentState.selectedNetworkBssid) ||
                it.ssid == trimmedTarget
        }
        val isSecured = currentState.selectedNetworkIsSecured ?: matchedNetwork?.isSecured ?: true
        val passphrase = currentState.wpa2Passphrase

        if (isSecured) {
            if (passphrase.isEmpty()) {
                val promptTarget = matchedNetwork ?: ScannedWifiNetwork(
                    ssid = trimmedTarget,
                    bssid = currentState.selectedNetworkBssid.orEmpty(),
                    channel = 1,
                    rssiDbm = -50,
                    isSecured = true,
                    hasSavedPassword = currentState.savedSsids.contains(trimmedTarget),
                )
                _uiState.update { it.copy(passwordPromptNetwork = promptTarget) }
                return
            }
            if (passphrase.length !in 8..63) {
                reportQuickConnectFailure("Password must be 8–63 characters for WPA2 networks.")
                return
            }
            if (currentState.savePassphraseEncrypted) {
                PassphraseKeystore.saveEncrypted(appContext, passphrase)
                PassphraseKeystore.saveNetworkCredentials(appContext, trimmedTarget, passphrase)
            }
        } else if (currentState.savePassphraseEncrypted) {
            PassphraseKeystore.saveLastSelectedSsid(appContext, trimmedTarget)
        }

        val refreshedSavedSsids = if (currentState.savePassphraseEncrypted) {
            PassphraseKeystore.getSavedSsids(appContext)
        } else {
            emptySet()
        }

        val connectPassChars = if (isSecured) passphrase.toCharArray() else CharArray(0)
        val profile = setActiveSupervisorProfile(
            ssid = targetSsid,
            passphraseChars = connectPassChars,
            wantVpn = true,
        )
        manualDisconnectRequested = false
        awaitingUsbReplugResume = false
        lastRecordedDropReason = null

        lastBringupAction = "connect"
        usbReplugWatcherJob?.cancel()
        usbReplugWatcherJob = null
        quickConnectJob?.cancel()
        supervisorJob?.cancel()

        val launchedJob = viewModelScope.launch {
            quickConnectOwnsFlow = true
            supervisorInReconnectOrTransition = true
            Mt7601uSessionController.setSupervisorHoldForeground(true)
            Mt7601uSessionController.updateSupervisorNotification(
                title = "Wi-Fi Connecting ($trimmedTarget)",
                text = "Checking USB adapter...",
                ongoing = true,
            )
            _uiState.update {
                it.copy(
                    latestFailureReport = null,
                    isQuickScanOrConnectRunning = true,
                    savedSsids = refreshedSavedSsids,
                    hasSavedEncryptedPassphrase = PassphraseKeystore.hasSavedPassphrase(appContext),
                    scannedNetworks = WifiNetworkListMerger.merge(
                        passiveResult = it.mt7601uPassiveScanResult,
                        activeResult = it.mt7601uActiveScanResult,
                        savedSsids = refreshedSavedSsids,
                    ),
                    quickConnectStatus = QuickConnectStatus.Connecting("Checking USB adapter..."),
                )
            }
            runSupervisorAttachAndConnect(profile, isUsbResume = false)
        }
        quickConnectJob = launchedJob
        supervisorJob = launchedJob
    }

    private fun launchSupervisedSessionOnly(
        device: UsbDevice,
        targetSsid: String,
        passphraseChars: CharArray,
    ) {
        val profile = setActiveSupervisorProfile(
            ssid = targetSsid,
            passphraseChars = passphraseChars,
            wantVpn = false,
        )
        manualDisconnectRequested = false
        awaitingUsbReplugResume = false
        lastRecordedDropReason = null
        usbReplugWatcherJob?.cancel()
        usbReplugWatcherJob = null
        supervisorJob?.cancel()
        supervisorJob = viewModelScope.launch {
            supervisorInReconnectOrTransition = true
            Mt7601uSessionController.setSupervisorHoldForeground(true)
            Mt7601uSessionController.updateSupervisorNotification(
                title = "Wi-Fi Connecting (${profile.ssid})",
                text = "Starting Step 17a persistent session...",
                ongoing = true,
            )
            val err = startSessionAndAwaitConnected(device, profile)
            if (err != null) {
                supervisorInReconnectOrTransition = false
                if (!manualDisconnectRequested && findTargetWifiUsbDevice() == null) {
                    enterUsbUnpluggedWaitState(profile, "USB unplugged during connect ($err)")
                } else if (!manualDisconnectRequested) {
                    val failMsg = "Connect failed at ${nowLogTimestamp()}: $err"
                    appendBothDirect(LogLevel.ERROR, failMsg, null)
                    val (title, text) = ReconnectBackoffPolicy.formatFailedNotification(profile.ssid, null, err)
                    Mt7601uSessionController.releaseSupervisorForeground(
                        context = appContext,
                        removeNotification = false,
                        finalTitle = title,
                        finalText = text,
                    )
                    clearActiveSupervisorProfile()
                    reportQuickConnectFailure(err)
                }
                return@launch
            }
            appendBothDirect(
                LogLevel.SUCCESS,
                "Wi-Fi connected at ${nowLogTimestamp()} -> \"${profile.ssid}\"",
                null,
            )
            supervisorInReconnectOrTransition = false
            syncQuickConnectStatusFromControllers()
            superviseActiveLink(profile)
        }
    }

    private suspend fun runSupervisorAttachAndConnect(
        profile: SupervisorSessionProfile,
        isUsbResume: Boolean,
    ) {
        try {
            val initResult = ensureAdapterInitializedForRadio(
                showOverlay = !isUsbResume,
                overlayTitle = "Initializing Adapter for ${profile.ssid.trim()}",
            ) { stage ->
                Mt7601uSessionController.updateSupervisorNotification(
                    title = if (isUsbResume) "USB Resuming (${profile.ssid})" else "Wi-Fi Connecting (${profile.ssid})",
                    text = stage,
                    ongoing = true,
                )
                _uiState.update { st ->
                    st.copy(quickConnectStatus = QuickConnectStatus.Connecting(stage))
                }
            }
            val device = initResult.getOrElse { err ->
                val msg = err.message ?: "Adapter initialization failed"
                if (!manualDisconnectRequested &&
                    isUsbResume &&
                    findTargetWifiUsbDevice() == null &&
                    findTargetMassStorageUsbDevice() == null
                ) {
                    enterUsbUnpluggedWaitState(profile, "USB unplugged during resume ($msg)")
                    return
                }
                if (!manualDisconnectRequested && isUsbResume) {
                    // Dongle returned but init failed (e.g. cold switch glitch); enter backoff retry
                    supervisorInReconnectOrTransition = true
                    attemptAutoReconnectWithBackoff(profile, "USB resume error: $msg")
                    return
                }
                Mt7601uSessionController.releaseSupervisorForeground(
                    context = appContext,
                    removeNotification = !isUsbResume,
                    finalTitle = if (isUsbResume) "Wi-Fi Failed (${profile.ssid})" else null,
                    finalText = if (isUsbResume) msg else null,
                )
                clearActiveSupervisorProfile()
                reportQuickConnectFailure(msg)
                return
            }

            if (manualDisconnectRequested) return

            val err = startSessionAndAwaitConnected(device, profile)
            if (err != null) {
                if (!manualDisconnectRequested &&
                    findTargetWifiUsbDevice() == null &&
                    findTargetMassStorageUsbDevice() == null
                ) {
                    enterUsbUnpluggedWaitState(profile, "USB unplugged while connecting ($err)")
                    return
                }
                if (!manualDisconnectRequested && isUsbResume) {
                    attemptAutoReconnectWithBackoff(profile, "Reconnect after USB replug ($err)")
                    return
                }
                val failMsg = "Wi-Fi connect failed at ${nowLogTimestamp()}: $err"
                appendBothDirect(LogLevel.ERROR, failMsg, null)
                val (fTitle, fText) = ReconnectBackoffPolicy.formatFailedNotification(profile.ssid, null, err)
                Mt7601uSessionController.releaseSupervisorForeground(
                    context = appContext,
                    removeNotification = false,
                    finalTitle = fTitle,
                    finalText = fText,
                )
                clearActiveSupervisorProfile()
                reportQuickConnectFailure(err)
                return
            }

            appendBothDirect(
                LogLevel.SUCCESS,
                if (isUsbResume) {
                    "Resumed after USB replug at ${nowLogTimestamp()} -> \"${profile.ssid}\""
                } else {
                    "Wi-Fi connected at ${nowLogTimestamp()} -> \"${profile.ssid}\""
                },
                null,
            )

            if (profile.wantVpn) {
                val vpnErr = startAndAwaitVpnReady(profile, isReconnect = isUsbResume)
                if (vpnErr != null) {
                    if (!manualDisconnectRequested && findTargetWifiUsbDevice() == null) {
                        enterUsbUnpluggedWaitState(profile, "USB unplugged during VPN start")
                        return
                    }
                    stopVpnForSupervisorAndAwaitIdle(vpnErr)
                    stopSessionForSupervisorAndAwaitIdle(vpnErr, detached = false)
                    val (fTitle, fText) = ReconnectBackoffPolicy.formatFailedNotification(profile.ssid, null, vpnErr)
                    Mt7601uSessionController.releaseSupervisorForeground(
                        context = appContext,
                        removeNotification = false,
                        finalTitle = fTitle,
                        finalText = fText,
                    )
                    clearActiveSupervisorProfile()
                    reportQuickConnectFailure(vpnErr)
                    return
                }
            }

            quickConnectOwnsFlow = false
            supervisorInReconnectOrTransition = false
            _uiState.update { st -> st.copy(isQuickScanOrConnectRunning = false) }
            syncQuickConnectStatusFromControllers()
            superviseActiveLink(profile)
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            quickConnectOwnsFlow = false
            if (!awaitingUsbReplugResume && supervisorJob?.isActive != true) {
                supervisorInReconnectOrTransition = false
            }
            _uiState.update { st -> st.copy(isQuickScanOrConnectRunning = false) }
            syncQuickConnectStatusFromControllers()
        }
    }

    private suspend fun startSessionAndAwaitConnected(
        device: UsbDevice,
        profile: SupervisorSessionProfile,
    ): String? {
        val summary = device.toSummary(true)
        val previousResult = Mt7601uSessionController.lastResult.value
        _uiState.update {
            it.copy(
                sessionRestoreFailed = false,
                sessionStatusNote = "Starting Step 17a persistent session for \"${profile.ssid}\"...",
                phase = SwitchPhase.SessionConnecting(summary),
                quickConnectStatus = QuickConnectStatus.Connecting("Connecting to \"${profile.ssid}\" (Auth / WPA2 / DHCP)..."),
            )
        }
        Mt7601uSessionController.updateSupervisorNotification(
            title = "Wi-Fi Connecting (${profile.ssid})",
            text = "Auth / WPA2 handshake / DHCP...",
            ongoing = true,
        )
        appendBothDirect(
            LogLevel.STEP,
            "Step 17a: Persistent Session Connect (${nowLogTimestamp()}) -> \"${profile.ssid}\" (OFDM 6..54 Mbps, passphrase len=${profile.passphraseLength()})",
            null,
        )

        val rotated = DongleMacManager.rotateOnConnectIfEnabled(appContext)
        if (rotated != null) {
            val (oldMac, newMac) = rotated
            DongleMacManager.setPendingApply(
                pending = false,
                notice = "Auto-randomised MAC on connect: $newMac",
            )
            syncDongleMacState()
            appendBothDirect(
                LogLevel.INFO,
                "Auto-randomised dongle MAC on connect: ${oldMac ?: "Factory"} -> $newMac",
                DongleMacManager.PHONE_MAC_UNCHANGED_NOTE,
            )
        } else if (DongleMacManager.state.value.pendingApplyOnNextConnect) {
            val activeMac = DongleMacManager.state.value.activeMac ?: "Factory EEPROM MAC"
            DongleMacManager.setPendingApply(
                pending = false,
                notice = "Applied dongle MAC on connect: $activeMac",
            )
            syncDongleMacState()
            appendBothDirect(
                LogLevel.INFO,
                "Applying pending dongle MAC on connect: $activeMac",
                DongleMacManager.PHONE_MAC_UNCHANGED_NOTE,
            )
        }

        val passCopy = profile.copyPassphrase()
        Mt7601uSessionController.startSession(
            context = appContext,
            config = Mt7601uSessionController.PendingLaunchConfig(
                device = device,
                eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                targetSsid = profile.ssid,
                passphraseChars = passCopy,
                log = ::appendCompactDirect,
                fullLog = ::appendFullOnly,
                onMacRestoreCriticalError = { critMsg ->
                    _uiState.update { st ->
                        st.copy(
                            sessionRestoreFailed = true,
                            sessionStatusNote = critMsg,
                        )
                    }
                    failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                },
                exitOnDropForSupervisor = true,
                wantVpnOnRestore = profile.wantVpn,
            ),
        )

        val waitStartMs = System.currentTimeMillis()
        var lastLoggedStage = ""
        updateActiveStage("Connecting Wi-Fi (Auth/WPA2/DHCP)")
        while (System.currentTimeMillis() - waitStartMs < 90_000L) {
            if (manualDisconnectRequested || awaitingUsbReplugResume) {
                return "Cancelled"
            }
            val snap = Mt7601uSessionController.snapshot.value
            if (snap.state == SessionConnectionState.CONNECTED &&
                Mt7601uSessionController.isDataPathReady() &&
                Mt7601uSessionController.currentVpnLinkInfo() != null
            ) {
                val totalMs = System.currentTimeMillis() - waitStartMs
                appendLog(LogLevel.INFO, "Connect stage completed: Wi-Fi + DHCP ready (${totalMs}ms)")
                updateActiveStage("Wi-Fi connected")
                return null
            }
            val curRes = Mt7601uSessionController.lastResult.value
            val hasNewResult = curRes != null && curRes !== previousResult
            if ((hasNewResult || (System.currentTimeMillis() - waitStartMs > 1_200L && !Mt7601uSessionController.isActive())) &&
                snap.state == SessionConnectionState.IDLE
            ) {
                return curRes?.failureReason
                    ?: curRes?.dropReason
                    ?: curRes?.disconnectedReason
                    ?: _uiState.value.sessionStatusNote
                    ?: "Wi-Fi connection failed"
            }
            if (snap.state != SessionConnectionState.IDLE) {
                val stMsg = snap.statusText.ifBlank { "Connecting to \"${profile.ssid}\"..." }
                if (stMsg != lastLoggedStage) {
                    lastLoggedStage = stMsg
                    val elapsed = System.currentTimeMillis() - waitStartMs
                    updateActiveStage(stMsg)
                    appendLog(LogLevel.INFO, "Connect stage (${elapsed}ms): $stMsg")
                }
                Mt7601uSessionController.updateSupervisorNotification(
                    title = "Wi-Fi Connecting (${profile.ssid})",
                    text = stMsg,
                    ongoing = true,
                )
                _uiState.update { st ->
                    st.copy(quickConnectStatus = QuickConnectStatus.Connecting(stMsg))
                }
            }
            delay(150L)
        }
        val stuckMsg = "Stuck at Wi-Fi/DHCP handshake (90s timeout). Check signal, password, or router DHCP."
        AppExitTracker.recordStuckStage("Wi-Fi/DHCP handshake", stuckMsg)
        appendLog(LogLevel.ERROR, stuckMsg)
        return stuckMsg
    }

    private suspend fun startAndAwaitVpnReady(
        profile: SupervisorSessionProfile,
        isReconnect: Boolean,
    ): String? {
        val stageLabel = if (isReconnect) "Re-establishing VPN tunnel" else "Starting VPN tunnel"
        updateActiveStage(stageLabel)
        val prepStartMs = System.currentTimeMillis()
        val needsPrepare = withContext(Dispatchers.IO) {
            VpnService.prepare(appContext) != null
        }
        val prepElapsed = System.currentTimeMillis() - prepStartMs
        appendLog(LogLevel.INFO, "Connect stage: VPN permission check (${prepElapsed}ms, needsPrompt=$needsPrepare)")
        if (needsPrepare) {
            return "VPN permission not granted. Allow VPN access when prompted."
        }
        val statusMsg = "$stageLabel..."
        Mt7601uSessionController.updateSupervisorNotification(
            title = "Wi-Fi Connected (${profile.ssid})",
            text = statusMsg,
            ongoing = true,
        )
        _uiState.update {
            it.copy(quickConnectStatus = QuickConnectStatus.Connecting(statusMsg))
        }
        val prevVpnRes = Mt7601uVpnController.lastResult.value
        startVpn()

        val vpnWaitStart = System.currentTimeMillis()
        while (System.currentTimeMillis() - vpnWaitStart < 20_000L) {
            if (manualDisconnectRequested || awaitingUsbReplugResume) {
                return "Cancelled"
            }
            val vSnap = Mt7601uVpnController.snapshot.value
            if (vSnap.state == VpnBridgeState.ACTIVE) {
                val vpnElapsed = System.currentTimeMillis() - vpnWaitStart
                appendLog(LogLevel.INFO, "Connect stage completed: VPN tunnel active (${vpnElapsed}ms)")
                updateActiveStage("Connected (VPN active)")
                if (isReconnect) {
                    appendBothDirect(
                        LogLevel.SUCCESS,
                        "VPN re-established at ${nowLogTimestamp()} (${vSnap.tunAddress ?: "TUN"}) -> \"${profile.ssid}\"",
                        null,
                    )
                }
                return null
            }
            if (vSnap.state == VpnBridgeState.FAIL_CLOSED) {
                val vRes = Mt7601uVpnController.lastResult.value
                return vRes?.failureReason ?: vSnap.statusText
            }
            val vResNow = Mt7601uVpnController.lastResult.value
            if (vResNow != null && vResNow !== prevVpnRes && vSnap.state == VpnBridgeState.IDLE) {
                return vResNow.failureReason ?: vResNow.summaryHeadline
            }
            delay(100L)
        }
        val stuckMsg = "Stuck at $stageLabel (20s timeout). Possible causes: another VPN active, Always-On VPN blocking, or MIUI background restriction."
        AppExitTracker.recordStuckStage(stageLabel, stuckMsg)
        appendLog(LogLevel.ERROR, stuckMsg)
        return stuckMsg
    }

    private suspend fun superviseActiveLink(profile: SupervisorSessionProfile) {
        var lastNotifSec = -1L
        while (!manualDisconnectRequested && !awaitingUsbReplugResume) {
            val sSnap = Mt7601uSessionController.snapshot.value
            val vSnap = Mt7601uVpnController.snapshot.value
            val nowSec = System.currentTimeMillis() / 1000L

            if (sSnap.state == SessionConnectionState.CONNECTED && nowSec != lastNotifSec) {
                lastNotifSec = nowSec
                val dropSuffix = lastRecordedDropReason?.let { " · Last drop: $it" }.orEmpty()
                val title = if (vSnap.state == VpnBridgeState.ACTIVE) {
                    "Wi-Fi Connected (${profile.ssid}) · VPN Active"
                } else {
                    "Wi-Fi Connected (${profile.ssid})"
                }
                val body = buildString {
                    append("IP ${sSnap.leasedIp ?: vSnap.tunAddress ?: "?"}")
                    sSnap.currentTxRateMbps?.let { append(" · TX ${it} Mbps") }
                    if (vSnap.state == VpnBridgeState.ACTIVE) {
                        append(" · VPN TX=${vSnap.txPackets}p RX=${vSnap.rxPackets}p")
                    }
                    append(dropSuffix)
                }
                Mt7601uSessionController.updateSupervisorNotification(title, body, ongoing = true)
            }

            val wifiPresent = findTargetWifiUsbDevice() != null
            if (!wifiPresent && !awaitingUsbReplugResume && !manualDisconnectRequested) {
                enterUsbUnpluggedWaitState(profile, "Dongle removed (${nowLogTimestamp()})")
                return
            }

            val sessionActive = Mt7601uSessionController.isActive()
            val lastSessRes = Mt7601uSessionController.lastResult.value
            if (!sessionActive && sSnap.state == SessionConnectionState.IDLE) {
                if (manualDisconnectRequested || awaitingUsbReplugResume) return

                if (!wifiPresent) {
                    enterUsbUnpluggedWaitState(profile, "Dongle removed (${nowLogTimestamp()})")
                    return
                }

                val dropReason = lastSessRes?.dropReason
                    ?: Mt7601uSessionController.lastDropReason.value
                    ?: lastSessRes?.failureReason
                    ?: lastSessRes?.disconnectedReason
                    ?: "Link dropped"

                val hardCapReached = dropReason.contains("hard cap", ignoreCase = true) ||
                    (lastSessRes?.disconnectedReason?.contains("hard cap", ignoreCase = true) == true)
                val macFailed = lastSessRes != null && !lastSessRes.macSysCtrlVerifiedZero

                if (!ReconnectBackoffPolicy.shouldAutoReconnectOnDrop(
                        hasConnectedPreviously = true,
                        userRequestedStop = manualDisconnectRequested,
                        deviceDetached = awaitingUsbReplugResume || !wifiPresent,
                        hardCapReached = hardCapReached,
                        macRestoreFailed = macFailed,
                        dropReason = lastSessRes?.dropReason ?: dropReason,
                        failureReason = lastSessRes?.failureReason,
                    )
                ) {
                    val endMsg = "Session ended at ${nowLogTimestamp()} ($dropReason)"
                    appendBothDirect(LogLevel.WARN, endMsg, null)
                    supervisorInReconnectOrTransition = true
                    if (Mt7601uVpnController.isActive()) {
                        stopVpnForSupervisorAndAwaitIdle("Session ended: $dropReason")
                    }
                    supervisorInReconnectOrTransition = false
                    Mt7601uSessionController.releaseSupervisorForeground(
                        context = appContext,
                        removeNotification = false,
                        finalTitle = "Wi-Fi Disconnected (${profile.ssid})",
                        finalText = endMsg,
                    )
                    clearActiveSupervisorProfile()
                    if (lastSessRes?.failed == true) {
                        reportQuickConnectFailure(dropReason)
                    } else {
                        _uiState.update { st ->
                            st.copy(isQuickScanOrConnectRunning = false, quickConnectStatus = QuickConnectStatus.Idle)
                        }
                    }
                    return
                }

                val recovered = attemptAutoReconnectWithBackoff(profile, dropReason)
                if (!recovered) {
                    return
                }
                lastNotifSec = -1L
                continue
            }

            delay(250L)
        }
    }

    private suspend fun attemptAutoReconnectWithBackoff(
        profile: SupervisorSessionProfile,
        dropReason: String,
    ): Boolean {
        supervisorInReconnectOrTransition = true
        quickConnectOwnsFlow = true
        lastRecordedDropReason = dropReason
        val dropTs = nowLogTimestamp()
        appendBothDirect(
            LogLevel.WARN,
            "Wi-Fi link dropped at $dropTs: $dropReason — auto-reconnect with backoff 2s, 5s, 10s",
            null,
        )

        val (dropTitle, dropText) = ReconnectBackoffPolicy.formatReconnectingNotification(
            ssid = profile.ssid,
            dropReason = dropReason,
            attempt = 1,
            maxAttempts = ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS,
            backoffDelayMs = ReconnectBackoffPolicy.BACKOFF_DELAYS_MS.first(),
            attemptingNow = false,
        )
        Mt7601uSessionController.updateSupervisorNotification(dropTitle, dropText, ongoing = true)
        _uiState.update {
            it.copy(
                quickConnectStatus = QuickConnectStatus.Connecting(dropText),
                isQuickScanOrConnectRunning = false,
            )
        }

        if (Mt7601uVpnController.isActive() || _uiState.value.vpnSnapshot.state != VpnBridgeState.IDLE) {
            stopVpnForSupervisorAndAwaitIdle("Wi-Fi link dropped: $dropReason")
            if (manualDisconnectRequested || awaitingUsbReplugResume) return false
            Mt7601uSessionController.updateSupervisorNotification(dropTitle, dropText, ongoing = true)
        }

        var lastAttemptError: String? = null
        for (attempt in 1..ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS) {
            val delayMs = ReconnectBackoffPolicy.delayMsForAttempt(attempt) ?: break
            val (waitTitle, waitText) = ReconnectBackoffPolicy.formatReconnectingNotification(
                ssid = profile.ssid,
                dropReason = dropReason,
                attempt = attempt,
                maxAttempts = ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS,
                backoffDelayMs = delayMs,
                attemptingNow = false,
            )
            Mt7601uSessionController.updateSupervisorNotification(waitTitle, waitText, ongoing = true)
            _uiState.update { it.copy(quickConnectStatus = QuickConnectStatus.Connecting(waitText)) }
            appendBothDirect(
                LogLevel.INFO,
                "Auto-reconnect attempt $attempt/${ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS} scheduled in ${delayMs / 1000L}s (${nowLogTimestamp()})...",
                null,
            )

            var slept = 0L
            while (slept < delayMs) {
                if (manualDisconnectRequested || awaitingUsbReplugResume) return false
                if (findTargetWifiUsbDevice() == null && findTargetMassStorageUsbDevice() == null) {
                    enterUsbUnpluggedWaitState(profile, "USB unplugged during reconnect wait")
                    return false
                }
                val slice = minOf(150L, delayMs - slept)
                delay(slice)
                slept += slice
            }

            if (manualDisconnectRequested || awaitingUsbReplugResume) return false

            val attemptTs = nowLogTimestamp()
            appendBothDirect(
                LogLevel.STEP,
                "Auto-reconnect attempt $attempt/${ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS} started at $attemptTs -> \"${profile.ssid}\"",
                null,
            )
            val (tryTitle, tryText) = ReconnectBackoffPolicy.formatReconnectingNotification(
                ssid = profile.ssid,
                dropReason = dropReason,
                attempt = attempt,
                maxAttempts = ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS,
                backoffDelayMs = delayMs,
                attemptingNow = true,
            )
            Mt7601uSessionController.updateSupervisorNotification(tryTitle, tryText, ongoing = true)
            _uiState.update { it.copy(quickConnectStatus = QuickConnectStatus.Connecting(tryText)) }

            val initRes = ensureAdapterInitializedForRadio(showOverlay = false) { stage ->
                val stageText = "Attempt $attempt/${ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS}: $stage"
                Mt7601uSessionController.updateSupervisorNotification(tryTitle, stageText, ongoing = true)
                _uiState.update { it.copy(quickConnectStatus = QuickConnectStatus.Connecting(stageText)) }
            }
            val device = initRes.getOrElse { err ->
                val initErr = err.message ?: "Adapter unavailable"
                if (manualDisconnectRequested || awaitingUsbReplugResume) return false
                if (findTargetWifiUsbDevice() == null && findTargetMassStorageUsbDevice() == null) {
                    enterUsbUnpluggedWaitState(profile, "USB unplugged during retry $attempt ($initErr)")
                    return false
                }
                lastAttemptError = initErr
                appendBothDirect(
                    LogLevel.WARN,
                    "Auto-reconnect attempt $attempt/${ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS} failed at ${nowLogTimestamp()}: $initErr",
                    null,
                )
                continue
            }

            val connectErr = startSessionAndAwaitConnected(device, profile)
            if (manualDisconnectRequested || awaitingUsbReplugResume) return false

            if (connectErr == null) {
                val okTs = nowLogTimestamp()
                appendBothDirect(
                    LogLevel.SUCCESS,
                    "Auto-reconnect succeeded at $okTs (attempt $attempt/${ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS}) -> \"${profile.ssid}\"",
                    "Recovered from drop: $dropReason",
                )
                if (profile.wantVpn) {
                    val vpnErr = startAndAwaitVpnReady(profile, isReconnect = true)
                    if (vpnErr != null) {
                        if (manualDisconnectRequested || awaitingUsbReplugResume) return false
                        if (findTargetWifiUsbDevice() == null) {
                            enterUsbUnpluggedWaitState(profile, "USB unplugged while re-establishing VPN")
                            return false
                        }
                        lastAttemptError = vpnErr
                        appendBothDirect(
                            LogLevel.WARN,
                            "VPN re-establish failed at ${nowLogTimestamp()} on attempt $attempt: $vpnErr",
                            null,
                        )
                        stopVpnForSupervisorAndAwaitIdle(vpnErr)
                        stopSessionForSupervisorAndAwaitIdle(vpnErr, detached = false)
                        continue
                    }
                }
                quickConnectOwnsFlow = false
                supervisorInReconnectOrTransition = false
                syncQuickConnectStatusFromControllers()
                return true
            } else {
                // Ensure session fully stopped before next backoff attempt
                if (Mt7601uSessionController.isActive()) {
                    stopSessionForSupervisorAndAwaitIdle("Retry $attempt cleanup", detached = findTargetWifiUsbDevice() == null)
                }
                if (manualDisconnectRequested || awaitingUsbReplugResume) return false
                if (findTargetWifiUsbDevice() == null && findTargetMassStorageUsbDevice() == null) {
                    enterUsbUnpluggedWaitState(profile, "USB unplugged during retry $attempt ($connectErr)")
                    return false
                }
                lastAttemptError = connectErr
                appendBothDirect(
                    LogLevel.WARN,
                    "Auto-reconnect attempt $attempt/${ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS} failed at ${nowLogTimestamp()}: $connectErr",
                    null,
                )
            }
        }

        val failTs = nowLogTimestamp()
        val detail = lastAttemptError ?: "All ${ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS} reconnect attempts failed"
        val failMsg = "Auto-reconnect FAILED at $failTs after ${ReconnectBackoffPolicy.MAX_RETRY_ATTEMPTS} attempts (Drop: $dropReason; Last: $detail)"
        appendBothDirect(LogLevel.ERROR, failMsg, null)
        quickConnectOwnsFlow = false
        supervisorInReconnectOrTransition = false
        val (failTitle, failNotifText) = ReconnectBackoffPolicy.formatFailedNotification(
            ssid = profile.ssid,
            dropReason = dropReason,
            errorDetail = detail,
        )
        Mt7601uSessionController.releaseSupervisorForeground(
            context = appContext,
            removeNotification = false,
            finalTitle = failTitle,
            finalText = failNotifText,
        )
        clearActiveSupervisorProfile()
        reportQuickConnectFailure(failMsg)
        return false
    }

    private fun handleSupervisorUsbDetached(reason: String) {
        val profile = activeSupervisorProfile ?: return
        if (manualDisconnectRequested || awaitingUsbReplugResume) return
        enterUsbUnpluggedWaitState(profile, reason)
    }

    private fun enterUsbUnpluggedWaitState(
        profile: SupervisorSessionProfile,
        reason: String,
    ) {
        if (manualDisconnectRequested || awaitingUsbReplugResume) return
        awaitingUsbReplugResume = true
        supervisorInReconnectOrTransition = true
        quickConnectOwnsFlow = true
        lastRecordedDropReason = reason

        val ts = nowLogTimestamp()
        appendBothDirect(
            LogLevel.WARN,
            "USB dongle unplugged at $ts: $reason — stopping VPN & session cleanly; waiting to resume \"${profile.ssid}\"",
            null,
        )

        val (notifTitle, notifText) = ReconnectBackoffPolicy.formatUsbUnpluggedNotification(profile.ssid, reason)
        Mt7601uSessionController.setSupervisorHoldForeground(true)
        Mt7601uSessionController.updateSupervisorNotification(notifTitle, notifText, ongoing = true)
        _uiState.update {
            it.copy(
                isQuickScanOrConnectRunning = false,
                firmwareState = if (findTargetWifiUsbDevice() == null) {
                    it.firmwareState.copy(firmwareRunning = null, lastComReg0Value = null)
                } else {
                    it.firmwareState
                },
                mt7601uRxdcCalResult = if (findTargetWifiUsbDevice() == null) null else it.mt7601uRxdcCalResult,
                quickConnectStatus = QuickConnectStatus.Connecting(notifText),
            )
        }

        // Hand off lifecycle from supervisorJob to usbReplugWatcherJob
        val oldSupervisor = supervisorJob
        supervisorJob = null
        usbReplugWatcherJob?.cancel()
        usbReplugWatcherJob = viewModelScope.launch {
            if (oldSupervisor != null && oldSupervisor.isActive && oldSupervisor !== coroutineContext[Job]) {
                oldSupervisor.cancel()
            }
            if (Mt7601uVpnController.isActive() || _uiState.value.vpnSnapshot.state != VpnBridgeState.IDLE) {
                stopVpnForSupervisorAndAwaitIdle("USB dongle unplugged")
            }
            if (Mt7601uSessionController.isActive()) {
                stopSessionForSupervisorAndAwaitIdle("USB dongle unplugged", detached = true)
            }
            if (manualDisconnectRequested) return@launch

            Mt7601uSessionController.updateSupervisorNotification(notifTitle, notifText, ongoing = true)
            _uiState.update {
                it.copy(quickConnectStatus = QuickConnectStatus.Connecting(notifText))
            }

            // Drain any stale attach signals before waiting
            while (usbAttachSignalChannel.tryReceive().isSuccess) Unit

            while (isActive && !manualDisconnectRequested && awaitingUsbReplugResume) {
                val presentDev = findTargetWifiUsbDevice() ?: findTargetMassStorageUsbDevice()
                if (presentDev != null) {
                    delay(500L)
                    refreshDevices(silent = true)
                    val stableDev = findTargetWifiUsbDevice() ?: findTargetMassStorageUsbDevice()
                    if (stableDev != null && !manualDisconnectRequested && awaitingUsbReplugResume) {
                        val devLabel = formatVidPid(stableDev.vendorId, stableDev.productId)
                        appendBothDirect(
                            LogLevel.STEP,
                            "USB dongle returned ($devLabel) at ${nowLogTimestamp()} — resuming \"${profile.ssid}\"...",
                            null,
                        )
                        awaitingUsbReplugResume = false
                        Mt7601uSessionController.updateSupervisorNotification(
                            title = "USB Resuming (${profile.ssid})",
                            text = "Dongle $devLabel returned — initializing...",
                            ongoing = true,
                        )
                        _uiState.update {
                            it.copy(quickConnectStatus = QuickConnectStatus.Connecting("Dongle returned ($devLabel) — resuming..."))
                        }
                        val resumedJob = viewModelScope.launch {
                            runSupervisorAttachAndConnect(profile, isUsbResume = true)
                        }
                        quickConnectJob = resumedJob
                        supervisorJob = resumedJob
                        return@launch
                    }
                }
                withTimeoutOrNull(1_000L) {
                    usbAttachSignalChannel.receive()
                }
            }
        }
    }

    private suspend fun stopVpnForSupervisorAndAwaitIdle(reason: String) {
        if (!Mt7601uVpnController.isActive() && _uiState.value.vpnSnapshot.state == VpnBridgeState.IDLE) {
            return
        }
        Mt7601uVpnController.stopVpn(appContext, reason)
        val deadline = System.currentTimeMillis() + 6_000L
        while (System.currentTimeMillis() < deadline) {
            if (!Mt7601uVpnController.isActive() && _uiState.value.vpnSnapshot.state == VpnBridgeState.IDLE) {
                break
            }
            delay(100L)
        }
    }

    private suspend fun stopSessionForSupervisorAndAwaitIdle(reason: String, detached: Boolean) {
        if (!Mt7601uSessionController.isActive() && _uiState.value.sessionSnapshot.state == SessionConnectionState.IDLE) {
            return
        }
        Mt7601uSessionController.requestDisconnectAndAwaitResult(
            context = appContext,
            reason = reason,
            timeoutMs = 6_000L,
            detached = detached,
        )
    }

    private fun handleExternalManualStop(reason: String) {
        if (manualDisconnectRequested && activeSupervisorProfile == null && !awaitingUsbReplugResume) {
            return
        }
        appendBothDirect(
            LogLevel.STEP,
            "Stopped cleanly ($reason) at ${nowLogTimestamp()}",
            null,
        )
        Mt7601uSessionController.markManualStopOrUnplug()
        BackgroundPersistencePrefs.clearActiveSessionState(appContext)
        PassphraseKeystore.clearStickyRestorePassphrase(appContext)
        stopSupervisorOnUserRequest()
        Mt7601uSessionController.releaseSupervisorForeground(appContext, removeNotification = true)
        if (Mt7601uVpnController.isActive()) {
            Mt7601uVpnController.stopVpn(appContext, reason)
        }
        if (Mt7601uSessionController.isActive()) {
            Mt7601uSessionController.requestDisconnect(appContext, reason, detached = false)
        }
        _uiState.update {
            it.copy(
                isQuickScanOrConnectRunning = false,
                quickConnectStatus = QuickConnectStatus.Idle,
            )
        }
    }

    private fun setActiveSupervisorProfile(
        ssid: String,
        passphraseChars: CharArray,
        wantVpn: Boolean,
    ): SupervisorSessionProfile {
        activeSupervisorProfile?.zero()
        val created = SupervisorSessionProfile(
            ssid = ssid.trim(),
            passphraseChars = passphraseChars,
            wantVpn = wantVpn,
        )
        activeSupervisorProfile = created
        return created
    }

    private fun clearActiveSupervisorProfile() {
        activeSupervisorProfile?.zero()
        activeSupervisorProfile = null
    }

    private fun stopSupervisorOnUserRequest() {
        manualDisconnectRequested = true
        awaitingUsbReplugResume = false
        supervisorInReconnectOrTransition = false
        quickConnectOwnsFlow = false
        quickConnectJob?.cancel()
        quickConnectJob = null
        supervisorJob?.cancel()
        supervisorJob = null
        usbReplugWatcherJob?.cancel()
        usbReplugWatcherJob = null
        clearActiveSupervisorProfile()
    }

    private fun nowLogTimestamp(): String = timeFormatter.format(Date())

    fun disconnectFullSequence() {
        val ts = nowLogTimestamp()
        if (supervisorJob?.isActive == true || awaitingUsbReplugResume || activeSupervisorProfile != null) {
            appendBothDirect(LogLevel.STEP, "Disconnect requested by user at $ts", null)
        }
        Mt7601uSessionController.markManualStopOrUnplug()
        BackgroundPersistencePrefs.clearActiveSessionState(appContext)
        PassphraseKeystore.clearStickyRestorePassphrase(appContext)
        stopSupervisorOnUserRequest()
        Mt7601uSessionController.releaseSupervisorForeground(appContext, removeNotification = true)
        _uiState.update {
            it.copy(
                isQuickScanOrConnectRunning = false,
                quickConnectStatus = QuickConnectStatus.Idle,
            )
        }
        if (Mt7601uVpnController.isActive() || _uiState.value.vpnSnapshot.state != VpnBridgeState.IDLE) {
            Mt7601uVpnController.stopVpn(appContext, "User Stop VPN")
        } else if (Mt7601uSessionController.isActive() || _uiState.value.sessionSnapshot.state != SessionConnectionState.IDLE) {
            Mt7601uSessionController.requestDisconnect(appContext, "User Disconnect", detached = false)
        }
    }

    private fun syncQuickConnectStatusFromControllers() {
        if (quickConnectOwnsFlow || awaitingUsbReplugResume || supervisorInReconnectOrTransition) return
        _uiState.update { st ->
            if (st.isRunningPassiveScan || st.isRunningActiveScan) {
                return@update st
            }
            val sSnap = st.sessionSnapshot
            val vSnap = st.vpnSnapshot
            val sRes = st.mt7601uSessionResult
            val vRes = st.mt7601uVpnResult
            val ssidLabel = sSnap.ssid ?: st.openAuthAssocTargetSsid.trim().ifEmpty { "Wi-Fi" }

            val nextQuickStatus: QuickConnectStatus = when {
                vSnap.state == VpnBridgeState.ACTIVE -> QuickConnectStatus.Connected(
                    ssid = ssidLabel,
                    leasedIp = sSnap.leasedIp ?: vSnap.tunAddress,
                    txRateMbps = sSnap.currentTxRateMbps,
                    vpnActive = true,
                    txPackets = vSnap.txPackets,
                    rxPackets = vSnap.rxPackets,
                )
                vSnap.state == VpnBridgeState.STARTING -> QuickConnectStatus.Connecting("Starting VPN tunnel...")
                vSnap.state == VpnBridgeState.FAIL_CLOSED -> QuickConnectStatus.Failed(
                    vRes?.failureReason ?: vSnap.statusText,
                )
                vSnap.state == VpnBridgeState.STOPPING || sSnap.state == SessionConnectionState.DISCONNECTING ->
                    QuickConnectStatus.Connecting("Disconnecting...")
                sSnap.state == SessionConnectionState.CONNECTED -> QuickConnectStatus.Connected(
                    ssid = ssidLabel,
                    leasedIp = sSnap.leasedIp,
                    txRateMbps = sSnap.currentTxRateMbps,
                    vpnActive = false,
                )
                sSnap.state == SessionConnectionState.CONNECTING || sSnap.state == SessionConnectionState.RECONNECTING ->
                    QuickConnectStatus.Connecting(sSnap.statusText.ifBlank { "Connecting to \"$ssidLabel\"..." })
                else -> when {
                    st.quickConnectStatus is QuickConnectStatus.Failed -> st.quickConnectStatus
                    sRes != null && sRes.failed && st.quickConnectStatus is QuickConnectStatus.Connected ->
                        QuickConnectStatus.Failed(sRes.failureReason ?: sRes.disconnectedReason)
                    vRes != null && vRes.failed && st.quickConnectStatus is QuickConnectStatus.Connected ->
                        QuickConnectStatus.Failed(vRes.failureReason ?: vRes.stopReason)
                    else -> QuickConnectStatus.Idle
                }
            }
            if (nextQuickStatus == st.quickConnectStatus) st else st.copy(quickConnectStatus = nextQuickStatus)
        }
    }

    private suspend fun ensureAdapterInitializedForRadio(
        showOverlay: Boolean = false,
        overlayTitle: String = "Initializing USB Adapter",
        onStage: (String) -> Unit,
    ): Result<UsbDevice> {
        val overlaySteps = mutableListOf<StartupInitStep>()

        fun syncOverlay(
            completed: Boolean = false,
            hasError: Boolean = false,
            errorMessage: String? = null,
            errorReport: FailureDiagnosticsReport? = null,
        ) {
            if (!showOverlay) return
            _uiState.update {
                it.copy(
                    bringupOverlay = BringupOverlayState(
                        visible = true,
                        title = overlayTitle,
                        steps = overlaySteps.toList(),
                        completed = completed,
                        hasError = hasError,
                        errorMessage = errorMessage,
                        errorReport = errorReport,
                        canRetry = hasError,
                    ),
                )
            }
        }

        fun markOverlayStep(
            id: String,
            title: String,
            detail: String,
            status: StartupStepStatus,
        ) {
            if (!showOverlay) return
            val step = StartupInitStep(id = id, title = title, detail = detail, status = status)
            val idx = overlaySteps.indexOfFirst { it.id == id }
            if (idx >= 0) overlaySteps[idx] = step else overlaySteps += step
            syncOverlay()
        }

        fun failInitStep(stepId: String?, stepTitle: String, errorMsg: String): Result<UsbDevice> {
            val plainMsg = PlainErrorFormatter.toPlainMessage(errorMsg, ErrorCategory.USB)
            if (showOverlay) {
                if (stepId != null) {
                    val idx = overlaySteps.indexOfFirst { it.id == stepId }
                    val step = StartupInitStep(stepId, stepTitle, plainMsg, StartupStepStatus.ERROR)
                    if (idx >= 0) overlaySteps[idx] = step else overlaySteps += step
                }
                val report = buildFailureDiagnosticReport(
                    failingItem = stepTitle,
                    errorText = errorMsg,
                    domain = DiagnosticDomain.WIFI_STEP_OR_LINK,
                )
                syncOverlay(hasError = true, errorMessage = plainMsg, errorReport = report)
            }
            return Result.failure(IllegalStateException(errorMsg))
        }

        if (showOverlay) {
            syncOverlay()
        }

        val manager = usbManager
            ?: return failInitStep("usb_mgr", "USB Host Manager", "UsbManager unavailable")

        var wifiDev = findTargetWifiUsbDevice()
        if (wifiDev == null) {
            val massDev = findTargetMassStorageUsbDevice()
                ?: return failInitStep("usb_detect", "Detect MT7601U", "USB Wi-Fi dongle not attached. Plug in via OTG first.")
            markOverlayStep("mode_switch", "Mode Switch (148F:2878 -> 7601)", "Switching to Wi-Fi mode...", StartupStepStatus.RUNNING)
            onStage("Switching dongle from storage to Wi-Fi mode (Step 1)...")
            if (!ensureDevicePermission(manager, massDev, "148F:2878")) {
                return failInitStep("mode_switch", "Mode Switch (148F:2878 -> 7601)", "USB permission denied for 148F:2878")
            }
            val standardCbw = ScsiBotProtocol.buildScsiStartStopCbw(
                tag = 0x00000001,
                immed = false,
                loEj = true,
                start = false,
            )
            val (switchOk, switchErr) = sendScsiBotSwitchAndCheckCsw(manager, massDev, standardCbw)
            if (!switchOk) {
                return failInitStep("mode_switch", "Mode Switch (148F:2878 -> 7601)", "USB mode switch failed: $switchErr")
            }
            _uiState.update { it.copy(phase = SwitchPhase.AwaitingReenumeration) }
            val deadline = System.currentTimeMillis() + UsbTargetConstants.REENUMERATION_WAIT_MS
            while (System.currentTimeMillis() < deadline) {
                wifiDev = findTargetWifiUsbDevice()
                if (wifiDev != null) break
                delay(250L)
            }
            refreshDevices(silent = true)
            if (wifiDev == null) {
                return failInitStep("mode_switch", "Mode Switch (148F:2878 -> 7601)", "Dongle did not re-enumerate to 148F:7601 within 12s")
            }
            markOverlayStep("mode_switch", "Mode Switch (148F:2878 -> 7601)", "Switched to 148F:7601", StartupStepStatus.DONE)
        }

        markOverlayStep("usb_perm", "USB Permission (148F:7601)", "Checking USB access...", StartupStepStatus.RUNNING)
        if (!ensureDevicePermission(manager, wifiDev, "148F:7601")) {
            return failInitStep("usb_perm", "USB Permission (148F:7601)", "USB permission denied for 148F:7601")
        }
        markOverlayStep("usb_perm", "USB Permission (148F:7601)", "Granted", StartupStepStatus.DONE)

        val currentSnap = _uiState.value
        val skipInit = !OneTapReadyPolicy.shouldRunInit(
            adapterInitializedThisSession = adapterInitializedThisSession,
            initializedDeviceName = initializedUsbDeviceName,
            currentDeviceName = wifiDev.deviceName,
            hasFirmwareRunning = currentSnap.firmwareState.lastComReg0Value == 1,
            hasRxdcCalResult = currentSnap.mt7601uRxdcCalResult != null,
        )
        if (skipInit) {
            markOverlayStep("radio_ready", "MT7601U Radio State", "Adapter already ready in this session", StartupStepStatus.DONE)
            if (showOverlay) {
                syncOverlay(completed = true)
                delay(200L)
                _uiState.update { it.copy(bringupOverlay = BringupOverlayState()) }
            }
            return Result.success(wifiDev)
        }

        val cachedFw = currentSnap.firmwareState.cachedFirmware
            ?: Mt7601uFirmwareStorage.loadBundledOrCachedFirmware(appContext).getOrNull()?.also { loaded ->
                _uiState.update {
                    it.copy(
                        firmwareState = it.firmwareState.copy(
                            cachedFirmware = loaded,
                            isBundled = loaded.sourceLabel.contains("Bundled", ignoreCase = true),
                            statusNote = "Ready: ${loaded.sourceLabel} (${loaded.image.totalSize} B)",
                        ),
                    )
                }
            }

        markOverlayStep("mcu_probe", "MCU & COM_REG0 Probe", "Reading COM_REG0...", StartupStepStatus.RUNNING)
        onStage("Probing MT7601U MCU state...")
        val probe = Mt7601uUsbRecoveryHelper.probeAdapterState(manager, wifiDev, ::appendLog)
        if (probe.firmwareRunning) {
            appendLog(
                LogLevel.INFO,
                "MT_MCU_COM_REG0=0x00000001 — MCU/firmware already running on 148F:7601, skipping firmware upload",
                null,
            )
            _uiState.update {
                it.copy(
                    firmwareState = it.firmwareState.copy(
                        isUploading = false,
                        firmwareRunning = true,
                        lastComReg0Value = 1,
                        statusNote = "Firmware already running (COM_REG0=0x00000001)",
                    ),
                )
            }
            markOverlayStep("mcu_probe", "MCU & COM_REG0 Probe", "COM_REG0=0x00000001 (active)", StartupStepStatus.DONE)
        } else {
            markOverlayStep("mcu_probe", "MCU & COM_REG0 Probe", "Firmware upload required", StartupStepStatus.DONE)
            val fwToUpload = cachedFw
                ?: return failInitStep("fw_upload", "Firmware Load", "Firmware mt7601u.bin not cached. Download or import firmware first.")
            // Step 3: Firmware upload if COM_REG0 != 1
            markOverlayStep("fw_upload", "Firmware Upload (mt7601u.bin)", "Uploading ${fwToUpload.image.totalSize} B...", StartupStepStatus.RUNNING)
            onStage("Uploading firmware (Step 3/11)...")
            val dev3 = findTargetWifiUsbDevice() ?: wifiDev
            _uiState.update {
                it.copy(
                    phase = SwitchPhase.UploadingFirmware(dev3.toSummary(true)),
                    firmwareState = it.firmwareState.copy(
                        isUploading = true,
                        statusNote = "Uploading firmware to MT7601U...",
                    ),
                )
            }
            when (
                val fwOutcome = FirmwareLoaderKnownGood.loadFirmware(
                    manager = manager,
                    device = dev3,
                    fw = fwToUpload.image,
                    chunkPayloadBytes = FirmwareLoaderKnownGood.DEFAULT_CHUNK_PAYLOAD_BYTES,
                    skipVendorReset = FirmwareLoaderKnownGood.DEFAULT_SKIP_VENDOR_RESET,
                    useUsbRequestUrb = FirmwareLoaderKnownGood.DEFAULT_USE_USB_REQUEST_URB,
                    log = ::appendLog,
                )
            ) {
                is FirmwareLoaderKnownGood.FirmwareLoadOutcome.Completed -> {
                    _uiState.update {
                        it.copy(
                            firmwareState = it.firmwareState.copy(
                                isUploading = false,
                                firmwareRunning = fwOutcome.running,
                                lastComReg0Value = fwOutcome.comReg0Value,
                                statusNote = if (fwOutcome.running) {
                                    "Firmware running (COM_REG0=0x00000001)"
                                } else {
                                    "COM_REG0 != 1"
                                },
                            ),
                        )
                    }
                    if (!fwOutcome.running) {
                        return failInitStep("fw_upload", "Firmware Upload (mt7601u.bin)", "Firmware did not start (COM_REG0 != 1)")
                    }
                    markOverlayStep("fw_upload", "Firmware Upload (mt7601u.bin)", "COM_REG0=0x00000001", StartupStepStatus.DONE)
                }
                is FirmwareLoaderKnownGood.FirmwareLoadOutcome.Failed -> {
                    _uiState.update { it.copy(firmwareState = it.firmwareState.copy(isUploading = false)) }
                    return failInitStep("fw_upload", "Firmware Upload (mt7601u.bin)", "${fwOutcome.message}: ${fwOutcome.detail}")
                }
            }
        }

        // Step 4: EEPROM / MAC
        if (_uiState.value.mt7601uEepromResult == null) {
            markOverlayStep("eeprom", "EEPROM & MAC Read", "Reading adapter EEPROM...", StartupStepStatus.RUNNING)
            onStage("Reading EEPROM / MAC (Step 4/11)...")
            val dev4 = findTargetWifiUsbDevice() ?: wifiDev
            _uiState.update { it.copy(isReadingEeprom = true) }
            when (val res4 = Mt7601uEepromReader.readEepromAndMac(manager, dev4, ::appendLog)) {
                is Mt7601uEepromReader.EepromReadOutcome.Completed -> {
                    recordFactoryMacFromEeprom(res4.result)
                    _uiState.update {
                        it.copy(
                            isReadingEeprom = false,
                            mt7601uEepromResult = res4.result,
                            eepromStatusNote = "MAC=${res4.result.macAddress}",
                        )
                    }
                    markOverlayStep("eeprom", "EEPROM & MAC Read", "MAC=${res4.result.macAddress}", StartupStepStatus.DONE)
                }
                is Mt7601uEepromReader.EepromReadOutcome.FirmwareNotRunning -> {
                    _uiState.update { it.copy(isReadingEeprom = false) }
                    return failInitStep("eeprom", "EEPROM & MAC Read", "Firmware not running during EEPROM read")
                }
                is Mt7601uEepromReader.EepromReadOutcome.ChipNotResponding -> {
                    _uiState.update { it.copy(isReadingEeprom = false) }
                    return failInitStep("eeprom", "EEPROM & MAC Read", res4.message)
                }
                is Mt7601uEepromReader.EepromReadOutcome.Failed -> {
                    _uiState.update { it.copy(isReadingEeprom = false) }
                    return failInitStep("eeprom", "EEPROM & MAC Read", res4.message)
                }
            }
        }

        // Step 5: MCU command test (reset USB + retry once if EP 0x85 does not respond)
        if (_uiState.value.mt7601uMcuTestResult == null) {
            markOverlayStep("mcu_test", "MCU Command Channel", "Testing EP 0x85 responses...", StartupStepStatus.RUNNING)
            onStage("Testing MCU command channel (Step 5/11)...")
            val dev5 = findTargetWifiUsbDevice() ?: wifiDev
            _uiState.update { it.copy(isTestingMcu = true) }
            when (
                val res5 = Mt7601uUsbRecoveryHelper.runMcuTestWithResetRetry(
                    manager = manager,
                    device = dev5,
                    cachedFirmware = cachedFw?.image,
                    log = ::appendLog,
                )
            ) {
                is Mt7601uUsbRecoveryHelper.McuRecoveryResult.Success -> {
                    _uiState.update {
                        it.copy(
                            isTestingMcu = false,
                            mt7601uMcuTestResult = res5.result,
                            mcuStatusNote = res5.result.summaryHeadline,
                            firmwareState = it.firmwareState.copy(
                                firmwareRunning = true,
                                lastComReg0Value = 1,
                            ),
                        )
                    }
                    markOverlayStep("mcu_test", "MCU Command Channel", res5.result.summaryHeadline, StartupStepStatus.DONE)
                }
                is Mt7601uUsbRecoveryHelper.McuRecoveryResult.ReplugRequired -> {
                    _uiState.update {
                        it.copy(
                            isTestingMcu = false,
                            mcuStatusNote = res5.message,
                        )
                    }
                    return failInitStep("mcu_test", "MCU Command Channel", res5.message)
                }
            }
        }

        // Step 6: MAC init
        if (_uiState.value.mt7601uMacInitResult == null) {
            markOverlayStep("mac_init", "MAC Initialization", "Configuring MAC registers...", StartupStepStatus.RUNNING)
            onStage("Initializing MAC (Step 6/11)...")
            val dev6 = findTargetWifiUsbDevice() ?: wifiDev
            _uiState.update { it.copy(isInitializingMac = true) }
            when (
                val res6 = Mt7601uMacInitializer.initMac(
                    manager = manager,
                    device = dev6,
                    cachedEeprom = _uiState.value.mt7601uEepromResult,
                    log = ::appendLog,
                )
            ) {
                is Mt7601uMacInitializer.MacInitOutcome.Completed -> {
                    _uiState.update {
                        it.copy(
                            isInitializingMac = false,
                            mt7601uEepromResult = it.mt7601uEepromResult ?: res6.eepromLoaded,
                            mt7601uMacInitResult = res6.result,
                            macInitStatusNote = res6.result.summaryHeadline,
                        )
                    }
                    markOverlayStep("mac_init", "MAC Initialization", res6.result.summaryHeadline, StartupStepStatus.DONE)
                }
                is Mt7601uMacInitializer.MacInitOutcome.FirmwareNotRunning -> {
                    _uiState.update { it.copy(isInitializingMac = false) }
                    return failInitStep("mac_init", "MAC Initialization", "Firmware not running during MAC init")
                }
                is Mt7601uMacInitializer.MacInitOutcome.FailFastError -> {
                    _uiState.update { it.copy(isInitializingMac = false) }
                    return failInitStep("mac_init", "MAC Initialization", "${res6.stepOrRegister}: ${res6.detail}")
                }
            }
        }

        // Step 7: BBP check + WCID init
        if (_uiState.value.mt7601uBbpWcidResult == null) {
            markOverlayStep("bbp_wcid", "BBP & WCID Setup", "Checking BBP & WCID table...", StartupStepStatus.RUNNING)
            onStage("Checking BBP & WCID (Step 7/11)...")
            val dev7 = findTargetWifiUsbDevice() ?: wifiDev
            _uiState.update { it.copy(isCheckingBbpWcid = true) }
            when (
                val res7 = Mt7601uBbpWcidInitializer.runBbpCheckAndWcidInit(
                    manager = manager,
                    device = dev7,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                )
            ) {
                is Mt7601uBbpWcidInitializer.BbpWcidOutcome.Completed -> {
                    _uiState.update {
                        it.copy(
                            isCheckingBbpWcid = false,
                            mt7601uBbpWcidResult = res7.result,
                            bbpWcidStatusNote = res7.result.summaryHeadline,
                        )
                    }
                    markOverlayStep("bbp_wcid", "BBP & WCID Setup", res7.result.summaryHeadline, StartupStepStatus.DONE)
                }
                is Mt7601uBbpWcidInitializer.BbpWcidOutcome.FirmwareNotRunning -> {
                    _uiState.update { it.copy(isCheckingBbpWcid = false) }
                    return failInitStep("bbp_wcid", "BBP & WCID Setup", "Firmware not running during BBP/WCID init")
                }
                is Mt7601uBbpWcidInitializer.BbpWcidOutcome.BbpNotReady -> {
                    _uiState.update { it.copy(isCheckingBbpWcid = false) }
                    return failInitStep("bbp_wcid", "BBP & WCID Setup", res7.message)
                }
                is Mt7601uBbpWcidInitializer.BbpWcidOutcome.FailFastError -> {
                    _uiState.update { it.copy(isCheckingBbpWcid = false) }
                    return failInitStep("bbp_wcid", "BBP & WCID Setup", "${res7.stepOrRegister}: ${res7.detail}")
                }
            }
        }

        // Step 8: BBP init
        if (_uiState.value.mt7601uBbpInitResult == null) {
            markOverlayStep("bbp_init", "Baseband (BBP) Init", "Loading BBP table...", StartupStepStatus.RUNNING)
            onStage("Initializing baseband (Step 8/11)...")
            val dev8 = findTargetWifiUsbDevice() ?: wifiDev
            _uiState.update { it.copy(isInitializingBbp = true) }
            when (
                val res8 = Mt7601uBbpInitializer.initBbp(
                    manager = manager,
                    device = dev8,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                )
            ) {
                is Mt7601uBbpInitializer.BbpInitOutcome.Completed -> {
                    _uiState.update {
                        it.copy(
                            isInitializingBbp = false,
                            mt7601uBbpInitResult = res8.result,
                            bbpInitStatusNote = res8.result.summaryHeadline,
                        )
                    }
                    markOverlayStep("bbp_init", "Baseband (BBP) Init", res8.result.summaryHeadline, StartupStepStatus.DONE)
                }
                is Mt7601uBbpInitializer.BbpInitOutcome.FirmwareNotRunning -> {
                    _uiState.update { it.copy(isInitializingBbp = false) }
                    return failInitStep("bbp_init", "Baseband (BBP) Init", "Firmware not running during BBP init")
                }
                is Mt7601uBbpInitializer.BbpInitOutcome.FailFastError -> {
                    _uiState.update { it.copy(isInitializingBbp = false) }
                    return failInitStep("bbp_init", "Baseband (BBP) Init", "${res8.stepOrRegister}: ${res8.detail}")
                }
            }
        }

        // Step 9: RF init
        if (_uiState.value.mt7601uRfInitResult == null) {
            markOverlayStep("rf_init", "RF Radio Init", "Configuring RF registers...", StartupStepStatus.RUNNING)
            onStage("Initializing RF radio (Step 9/11)...")
            val dev9 = findTargetWifiUsbDevice() ?: wifiDev
            _uiState.update { it.copy(isInitializingRf = true) }
            when (
                val res9 = Mt7601uRfInitializer.initRf(
                    manager = manager,
                    device = dev9,
                    eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                )
            ) {
                is Mt7601uRfInitializer.RfInitOutcome.Completed -> {
                    _uiState.update {
                        it.copy(
                            isInitializingRf = false,
                            mt7601uRfInitResult = res9.result,
                            rfInitStatusNote = res9.result.summaryHeadline,
                        )
                    }
                    markOverlayStep("rf_init", "RF Radio Init", res9.result.summaryHeadline, StartupStepStatus.DONE)
                }
                is Mt7601uRfInitializer.RfInitOutcome.FirmwareNotRunning -> {
                    _uiState.update { it.copy(isInitializingRf = false) }
                    return failInitStep("rf_init", "RF Radio Init", "Firmware not running during RF init")
                }
                is Mt7601uRfInitializer.RfInitOutcome.FailFastError -> {
                    _uiState.update { it.copy(isInitializingRf = false) }
                    return failInitStep("rf_init", "RF Radio Init", "${res9.stepOrRegister}: ${res9.detail}")
                }
            }
        }

        // Step 10: Calibration
        if (_uiState.value.mt7601uCalResult == null) {
            markOverlayStep("cal", "Radio Calibration", "Calibrating TX/RX hardware...", StartupStepStatus.RUNNING)
            onStage("Running radio calibration (Step 10/11)...")
            val dev10 = findTargetWifiUsbDevice() ?: wifiDev
            _uiState.update { it.copy(isCalibrating = true) }
            when (
                val res10 = Mt7601uCalibrator.runCalibration(
                    manager = manager,
                    device = dev10,
                    eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                )
            ) {
                is Mt7601uCalibrator.CalOutcome.Completed -> {
                    _uiState.update {
                        it.copy(
                            isCalibrating = false,
                            mt7601uCalResult = res10.result,
                            calStatusNote = res10.result.summaryHeadline,
                        )
                    }
                    markOverlayStep("cal", "Radio Calibration", res10.result.summaryHeadline, StartupStepStatus.DONE)
                }
                is Mt7601uCalibrator.CalOutcome.FirmwareNotRunning -> {
                    _uiState.update { it.copy(isCalibrating = false) }
                    return failInitStep("cal", "Radio Calibration", "Firmware not running during calibration")
                }
                is Mt7601uCalibrator.CalOutcome.FailFastError -> {
                    _uiState.update { it.copy(isCalibrating = false) }
                    return failInitStep("cal", "Radio Calibration", "${res10.failedItem}: ${res10.detail}")
                }
            }
        }

        // Step 11: RXDC Cal
        if (_uiState.value.mt7601uRxdcCalResult == null) {
            markOverlayStep("rxdc", "RX DC Calibration", "Calibrating RX DC offset...", StartupStepStatus.RUNNING)
            onStage("Calibrating RX DC offset (Step 11/11)...")
            val dev11 = findTargetWifiUsbDevice() ?: wifiDev
            _uiState.update { it.copy(isRunningRxdcCal = true, rxdcCalRestoreFailed = false) }
            when (
                val res11 = Mt7601uRxdcCalibrator.runRxdcCalibration(
                    manager = manager,
                    device = dev11,
                    eepromBytes = _uiState.value.mt7601uEepromResult?.rawBytes,
                    log = ::appendCompactDirect,
                    fullLog = ::appendFullOnly,
                    onMacRestoreCriticalError = { critMsg ->
                        _uiState.update { st ->
                            st.copy(rxdcCalRestoreFailed = true, rxdcCalStatusNote = critMsg)
                        }
                        failSwitch("CRITICAL: MAC_SYS_CTRL != 0x00000000", critMsg)
                    },
                )
            ) {
                is Mt7601uRxdcCalibrator.RxdcCalOutcome.Completed -> {
                    _uiState.update {
                        it.copy(
                            isRunningRxdcCal = false,
                            rxdcCalRestoreFailed = false,
                            mt7601uRxdcCalResult = res11.result,
                            rxdcCalStatusNote = res11.result.summaryHeadline,
                        )
                    }
                    markOverlayStep("rxdc", "RX DC Calibration", res11.result.summaryHeadline, StartupStepStatus.DONE)
                }
                is Mt7601uRxdcCalibrator.RxdcCalOutcome.FirmwareNotRunning -> {
                    _uiState.update { it.copy(isRunningRxdcCal = false) }
                    return failInitStep("rxdc", "RX DC Calibration", "Firmware not running during RXDC cal")
                }
                is Mt7601uRxdcCalibrator.RxdcCalOutcome.FailFastError -> {
                    _uiState.update {
                        it.copy(isRunningRxdcCal = false, rxdcCalRestoreFailed = res11.restoreFailed)
                    }
                    return failInitStep("rxdc", "RX DC Calibration", "${res11.failedItem}: ${res11.detail}")
                }
            }
        }

        val readyDev = findTargetWifiUsbDevice()
            ?: return failInitStep("usb_ready", "Verify 148F:7601", "148F:7601 disconnected during initialization")
        adapterInitializedThisSession = true
        initializedUsbDeviceName = readyDev.deviceName
        _uiState.update { it.copy(adapterReadyThisSession = true) }
        if (showOverlay) {
            syncOverlay(completed = true)
            delay(350L)
            _uiState.update { it.copy(bringupOverlay = BringupOverlayState()) }
        }
        return Result.success(readyDev)
    }

    private fun appendStepSummary(
        step: Int,
        passed: Boolean,
        keyLine2: String,
        keyLine3: String,
        statusLine4: String,
        errorCode: String,
    ) {
        val (title, detail) = StepLogFormatter.formatFiveLineStepSummary(
            step = step,
            passed = passed,
            keyLine2 = keyLine2,
            keyLine3 = keyLine3,
            statusLine4 = statusLine4,
            errorCode = errorCode,
        )
        appendBothDirect(
            level = if (passed) LogLevel.SUCCESS else LogLevel.ERROR,
            title = title,
            detail = detail,
        )
    }

    private fun UsbDevice.toSummary(hasPermission: Boolean): UsbDeviceSummary {
        val ifaces = (0 until interfaceCount).map { idx ->
            val intf = getInterface(idx)
            val eps = (0 until intf.endpointCount).map { epIdx ->
                val ep = intf.getEndpoint(epIdx)
                UsbEndpointSummary(
                    address = ep.address,
                    direction = ep.direction,
                    type = ep.type,
                    maxPacketSize = ep.maxPacketSize,
                )
            }
            UsbInterfaceSummary(
                id = intf.id,
                interfaceClass = intf.interfaceClass,
                interfaceSubclass = intf.interfaceSubclass,
                interfaceProtocol = intf.interfaceProtocol,
                endpoints = eps,
            )
        }
        return UsbDeviceSummary(
            deviceName = deviceName,
            vendorId = vendorId,
            productId = productId,
            productName = sanitizeUsbDescriptorText(productName),
            manufacturerName = sanitizeUsbDescriptorText(manufacturerName),
            hasPermission = hasPermission,
            interfaces = ifaces,
            deviceClass = deviceClass,
            deviceSubclass = deviceSubclass,
            deviceProtocol = deviceProtocol,
            usbVersion = runCatching { version }.getOrNull(),
        )
    }

    private fun formatVidPid(vid: Int, pid: Int): String = "%04X:%04X".format(vid, pid)

    override fun onCleared() {
        super.onCleared()
        anrWatchdog?.stop()
        anrWatchdog = null
        updateCooldownJob?.cancel()
        updateCooldownJob = null
        if (!Mt7601uSessionController.isActive() && !Mt7601uVpnController.isActive()) {
            AppExitTracker.markCleanShutdown()
        }
        Mt7601uSessionController.setUiSupervisorAlive(false)
        quickConnectJob?.cancel()
        supervisorJob?.cancel()
        usbReplugWatcherJob?.cancel()
        clearActiveSupervisorProfile()
        pendingPermissionDeferred?.cancel()
        pendingPermissionDeferred = null
        reenumerationTimeoutJob?.cancel()
        runCatching { appContext.unregisterReceiver(usbReceiver) }
    }
}
