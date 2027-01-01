package com.example.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.R
import com.example.ui.theme.FailureDiagnosticsCard
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassCardFill
import com.example.ui.theme.GlassMeshBackground
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.GlassTopCard
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.update.ApkUpdateInstaller
import com.example.update.GitHubRepoConfig
import com.example.update.UpdateCooldownStateMachine
import com.example.update.UpdateErrorKind
import com.example.update.UpdateUiState
import com.example.usb.DiagnosticDomain
import com.example.usb.ErrorCategory
import com.example.usb.FailureDiagnosticInput
import com.example.usb.FailureDiagnosticsEngine
import com.example.usb.PlainErrorFormatter
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdatePage(
    updateState: UpdateUiState,
    onBack: () -> Unit,
    onCheckNow: () -> Unit,
    onToggleAutoCheck: (Boolean) -> Unit,
    onDownloadAndInstall: () -> Unit,
    onInstallDownloadedApk: () -> Unit,
    onOpenSystemInstaller: () -> Unit = {},
    onOpenUnknownSourcesSettings: () -> Unit,
    onOpenReleasePage: () -> Unit,
    onClearUpdateCache: () -> Unit,
    onCopySummaryLogs: () -> Unit,
) {
    BackHandler { onBack() }

    val hasError = updateState.errorKind != UpdateErrorKind.NONE
    val showUpdateDiagnostics = hasError &&
        !updateState.statusMessage.isNullOrBlank() &&
        (updateState.lastErrorWasManual ||
            updateState.errorKind == UpdateErrorKind.INSTALLER_PERMISSION ||
            updateState.errorKind == UpdateErrorKind.DOWNLOAD_FAILED ||
            updateState.errorKind == UpdateErrorKind.PRECHECK_FAILED ||
            updateState.errorKind == UpdateErrorKind.INSTALL_FAILED)

    val updateErrorReport = remember(
        showUpdateDiagnostics,
        updateState.errorKind,
        updateState.statusMessage,
        updateState.lastHttpStatusCode,
        updateState.rateLimitRemaining,
        updateState.installFailureReport,
        updateState.needsUnknownSourcesPermission,
    ) {
        if (!showUpdateDiagnostics) {
            null
        } else {
            updateState.installFailureReport ?: run {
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
                        failingItem = if (errDomain == DiagnosticDomain.APK_INSTALL) {
                            "APK Update Install"
                        } else {
                            "GitHub Releases Update"
                        },
                        errorText = updateState.statusMessage!!,
                        domain = errDomain,
                        httpStatusCode = updateState.lastHttpStatusCode,
                        rateLimitRemaining = updateState.rateLimitRemaining,
                        canRequestPackageInstalls = !updateState.needsUnknownSourcesPermission,
                    ),
                )
            }
        }
    }

    val accentColor = when {
        hasError -> MaterialTheme.colorScheme.error
        updateState.isRateLimited -> Color(0xFFFFC107)
        updateState.updateAvailable -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }

    GlassMeshBackground {
        Scaffold(
            modifier = Modifier
                .fillMaxSize()
                .testTag("update_page_root"),
            contentWindowInsets = WindowInsets.safeDrawing,
            containerColor = Color.Transparent,
            topBar = {
                TopAppBar(
                    navigationIcon = {
                        IconButton(
                            onClick = onBack,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("update_page_back_button"),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                                contentDescription = stringResource(R.string.action_back),
                            )
                        }
                    },
                    title = {
                        Column {
                            Text(
                                text = stringResource(R.string.tile_update),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = stringResource(R.string.subtitle_update_page),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = GlassCardFill.copy(alpha = 0.56f),
                        titleContentColor = MaterialTheme.colorScheme.onBackground,
                    ),
                )
            },
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                contentAlignment = Alignment.TopCenter,
            ) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .widthIn(max = 680.dp)
                        .testTag("update_page_list"),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Version & Release Summary
                    item(key = "update_summary") {
                        GlassTopCard(
                            modifier = Modifier.fillMaxWidth(),
                            accentBorderColor = accentColor,
                            accentBorderAlpha = if (hasError || updateState.updateAvailable) 0.72f else 0.44f,
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    GlassSurface(
                                        shape = RoundedCornerShape(12.dp),
                                        containerColor = accentColor.copy(alpha = 0.16f),
                                        borderColor = accentColor.copy(alpha = 0.45f),
                                    ) {
                                        Icon(
                                            imageVector = when {
                                                hasError -> Icons.Rounded.ErrorOutline
                                                !updateState.updateAvailable && updateState.releaseTag != null ->
                                                    Icons.Rounded.CheckCircle
                                                else -> Icons.Rounded.SystemUpdate
                                            },
                                            contentDescription = null,
                                            tint = accentColor,
                                            modifier = Modifier
                                                .padding(9.dp)
                                                .size(22.dp),
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE})",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            text = "Tracked repo: ${GitHubRepoConfig.PRIMARY_REPO}",
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = JetBrainsMonoFontFamily,
                                            ),
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }

                                if (!updateState.updatedToVersionLabel.isNullOrBlank() &&
                                    !updateState.updateAvailable &&
                                    !hasError
                                ) {
                                    Text(
                                        text = "Updated to ${updateState.updatedToVersionLabel}",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.tertiary,
                                    )
                                }

                                if (updateState.releaseTag != null) {
                                    val vLabel = updateState.cleanVersionLabel?.let { "v$it" } ?: updateState.releaseTag
                                    val codePart = updateState.parsedVersionCode?.let { " (code $it)" }.orEmpty()
                                    val repoPart = updateState.sourceRepo?.let { " from $it" }.orEmpty()
                                    Text(
                                        text = if (updateState.updateAvailable) {
                                            "Update available $vLabel$codePart$repoPart"
                                        } else {
                                            "Latest release: $vLabel$codePart$repoPart"
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (updateState.updateAvailable) {
                                            MaterialTheme.colorScheme.tertiary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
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
                                        val isComingSoon = updateState.updateAvailable &&
                                            (updateState.isUpdateComingSoon || !updateState.assetReady)
                                        val countdown = UpdateCooldownStateMachine.formatCountdown(updateState.comingSoonRemainingSec)
                                        val errorCategory = when (updateState.errorKind) {
                                            UpdateErrorKind.INSTALL_FAILED,
                                            UpdateErrorKind.INSTALLER_PERMISSION,
                                            UpdateErrorKind.PRECHECK_FAILED,
                                            -> ErrorCategory.APK_INSTALL
                                            else -> ErrorCategory.UPDATE_CHECK
                                        }
                                        val displayStatus = when {
                                            hasError -> PlainErrorFormatter.toPlainMessage(updateState.statusMessage, errorCategory)
                                            updateState.isRateLimited -> {
                                                val mins = GitHubRepoConfig.formatRateLimitRemainingMinutes(updateState.rateLimitResetUntilMs)
                                                if (mins > 0L) {
                                                    "Too many checks. Will check again in $mins min"
                                                } else {
                                                    updateState.statusMessage ?: "Too many checks. Please try again shortly."
                                                }
                                            }
                                            isComingSoon -> {
                                                val wf = updateState.workflowRunStatus?.let { " · build: $it" }.orEmpty()
                                                "Update coming soon — rechecking in $countdown$wf"
                                            }
                                            else -> updateState.statusMessage
                                                ?: "Tap Check Now to check ${GitHubRepoConfig.PRIMARY_REPO}."
                                        }
                                        Text(
                                            text = displayStatus,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = when {
                                                hasError -> MaterialTheme.colorScheme.error
                                                updateState.isRateLimited -> Color(0xFFFFC107)
                                                updateState.updateAvailable -> MaterialTheme.colorScheme.tertiary
                                                else -> MaterialTheme.colorScheme.onSurface
                                            },
                                        )
                                        if (!updateState.certWarningMessage.isNullOrBlank()) {
                                            Text(
                                                text = updateState.certWarningMessage,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color(0xFFFFC107),
                                                modifier = Modifier.testTag("update_page_cert_warning"),
                                            )
                                        }
                                        if (!updateState.systemInstallerFallbackMessage.isNullOrBlank()) {
                                            Text(
                                                text = updateState.systemInstallerFallbackMessage,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color(0xFFFFC107),
                                                modifier = Modifier.testTag("update_page_system_installer_message"),
                                            )
                                        }
                                        if (!updateState.systemInstallerFallbackMessage.isNullOrBlank()) {
                                            Text(
                                                text = updateState.systemInstallerFallbackMessage,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color(0xFFFFC107),
                                                modifier = Modifier.testTag("update_page_system_installer_message"),
                                            )
                                        }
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
                                                    .padding(top = 6.dp)
                                                    .testTag("update_page_download_progress"),
                                            )
                                            Text(
                                                text = "Downloading APK: ${updateState.downloadProgressPercent}%",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        } else if (updateState.isInstallingApk) {
                                            LinearProgressIndicator(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .padding(top = 6.dp)
                                                    .testTag("update_page_install_progress"),
                                            )
                                            Text(
                                                text = "Installing update...",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    if (updateState.updateAvailable) {
                                        val isComingSoonBtn = updateState.isUpdateComingSoon || !updateState.assetReady
                                        val btnCountdown = UpdateCooldownStateMachine.formatCountdown(updateState.comingSoonRemainingSec)
                                        Button(
                                            onClick = {
                                                when {
                                                    updateState.needsUnknownSourcesPermission -> onOpenUnknownSourcesSettings()
                                                    updateState.downloadedApkPath != null -> onInstallDownloadedApk()
                                                    updateState.hasDirectApkAsset -> onDownloadAndInstall()
                                                    else -> onOpenReleasePage()
                                                }
                                            },
                                            enabled = !updateState.isDownloadingApk && !updateState.isInstallingApk && !isComingSoonBtn,
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier
                                                .weight(1f)
                                                .minimumInteractiveComponentSize()
                                                .testTag("update_page_primary_button"),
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
                                                    updateState.isInstallingApk -> "Installing..."
                                                    isComingSoonBtn -> "Coming soon ($btnCountdown)"
                                                    updateState.needsUnknownSourcesPermission -> stringResource(R.string.action_allow_unknown_apps)
                                                    updateState.downloadedApkPath != null -> stringResource(R.string.action_install_apk)
                                                    updateState.hasDirectApkAsset -> stringResource(R.string.action_download_install_update)
                                                    else -> "Open Release"
                                                },
                                            )
                                        }
                                        OutlinedButton(
                                            onClick = onCheckNow,
                                            enabled = !updateState.isChecking && !updateState.isDownloadingApk,
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .testTag("update_page_recheck_button"),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.Refresh,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text("Recheck")
                                        }
                                    } else {
                                        Button(
                                            onClick = onCheckNow,
                                            enabled = !updateState.isChecking,
                                            shape = RoundedCornerShape(12.dp),
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .minimumInteractiveComponentSize()
                                                .testTag("update_page_check_button"),
                                        ) {
                                            if (updateState.isChecking) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(15.dp),
                                                    strokeWidth = 2.dp,
                                                    color = MaterialTheme.colorScheme.onPrimary,
                                                )
                                                Spacer(Modifier.width(8.dp))
                                            }
                                            Text("Check Now")
                                        }
                                    }
                                }

                                if (updateState.needsUnknownSourcesPermission &&
                                    (updateState.updateAvailable || updateState.errorKind == UpdateErrorKind.INSTALLER_PERMISSION)
                                ) {
                                    OutlinedButton(
                                        onClick = onOpenUnknownSourcesSettings,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .minimumInteractiveComponentSize()
                                            .testTag("update_page_allow_install_apps_button"),
                                    ) {
                                        Text(stringResource(R.string.action_allow_unknown_apps))
                                    }
                                }

                                if (!updateState.systemInstallerFallbackMessage.isNullOrBlank() &&
                                    updateState.downloadedApkPath != null
                                ) {
                                    OutlinedButton(
                                        onClick = onOpenSystemInstaller,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .minimumInteractiveComponentSize()
                                            .testTag("update_page_open_system_installer_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.SystemUpdate,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(stringResource(R.string.action_open_system_installer))
                                    }
                                }

                                if (updateState.updateAvailable) {
                                    OutlinedButton(
                                        onClick = onOpenReleasePage,
                                        shape = RoundedCornerShape(12.dp),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .minimumInteractiveComponentSize()
                                            .testTag("update_page_open_release_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.AutoMirrored.Rounded.OpenInNew,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text("Open Release in Browser")
                                    }
                                }
                            }
                        }
                    }

                    // Pre-install verification checks (shown if failed)
                    updateState.preInstallVerification?.let { preCheck ->
                        if (!preCheck.passed) {
                            item(key = "update_precheck") {
                                GlassCard(
                                    modifier = Modifier.fillMaxWidth(),
                                    accentBorderColor = MaterialTheme.colorScheme.error,
                                    accentBorderAlpha = 0.55f,
                                    containerColor = Color(0xFF28121B).copy(alpha = 0.65f),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(14.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        Text(
                                            text = "Pre-Install Checks",
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = MaterialTheme.colorScheme.onSurface,
                                        )
                                        preCheck.checks.forEach { chk ->
                                            Text(
                                                text = "${if (chk.passed) "PASS" else "FAIL"} · ${chk.label}: ${chk.detail}",
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    fontFamily = JetBrainsMonoFontFamily,
                                                ),
                                                color = if (chk.passed) {
                                                    MaterialTheme.colorScheme.tertiary
                                                } else {
                                                    MaterialTheme.colorScheme.error
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Detailed Diagnostics card on error
                    if (updateErrorReport != null) {
                        item(key = "update_diagnostics") {
                            FailureDiagnosticsCard(
                                report = updateErrorReport,
                                onCopySummary = onCopySummaryLogs,
                            )
                        }
                    }

                    // Preferences & Cache
                    item(key = "update_settings") {
                        GlassCard(
                            modifier = Modifier.fillMaxWidth(),
                            accentBorderAlpha = 0.36f,
                        ) {
                            Column(
                                modifier = Modifier.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = stringResource(R.string.label_auto_update_enabled),
                                        style = MaterialTheme.typography.bodyMedium,
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(end = 10.dp),
                                    )
                                    Switch(
                                        checked = updateState.autoCheckEnabled,
                                        onCheckedChange = onToggleAutoCheck,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("update_page_auto_switch"),
                                    )
                                }

                                GlassSurface(
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = stringResource(R.string.label_update_apk_cache),
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.Medium,
                                            )
                                            Text(
                                                text = ApkUpdateInstaller.formatCacheSizeBytes(updateState.updateCacheSizeBytes),
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    fontFamily = JetBrainsMonoFontFamily,
                                                ),
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                        TextButton(
                                            onClick = onClearUpdateCache,
                                            enabled = updateState.updateCacheSizeBytes > 0L &&
                                                !updateState.isDownloadingApk &&
                                                !updateState.isInstallingApk,
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .testTag("update_page_clear_cache_button"),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Rounded.DeleteSweep,
                                                contentDescription = null,
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Spacer(Modifier.width(4.dp))
                                            Text(stringResource(R.string.action_clear))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
