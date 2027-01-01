package com.example.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.SignalWifi4Bar
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.BuildConfig
import com.example.R
import com.example.ui.theme.GlassCard
import com.example.ui.theme.GlassSurface
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.update.ApkUpdateInstaller
import com.example.update.GitHubRepoConfig
import com.example.update.UpdateErrorKind
import com.example.update.UpdateUiState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.usb.BlocklistManager
import com.example.usb.DomainFilter
import com.example.usb.DongleMacManager
import com.example.usb.DongleMacUiState
import com.example.usb.FloatingBubblePolicy
import com.example.usb.FloatingBubbleSpeedMode
import com.example.usb.FloatingBubbleSpeedTextSize
import com.example.usb.FloatingBubbleStyle
import com.example.usb.FloatingBubbleVisibilityMode
import com.example.usb.FloatingSignalBubbleManager
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    keepRunningInBackground: Boolean,
    onSetKeepRunningInBackground: (Boolean) -> Unit,
    onShowMessage: (String) -> Unit,
    floatingSignalBubbleEnabled: Boolean = false,
    onSetFloatingSignalBubbleEnabled: (Boolean) -> Unit = {},
    floatingBubbleSizeDp: Int = FloatingBubblePolicy.DEFAULT_SIZE_DP,
    onSetFloatingBubbleSizeDp: (Int) -> Unit = {},
    floatingBubbleStyle: FloatingBubbleStyle = FloatingBubbleStyle.BARS,
    onSetFloatingBubbleStyle: (FloatingBubbleStyle) -> Unit = {},
    floatingBubbleVisibilityMode: FloatingBubbleVisibilityMode = FloatingBubbleVisibilityMode.ONLY_WHEN_DONGLE_CONNECTED,
    onSetFloatingBubbleVisibilityMode: (FloatingBubbleVisibilityMode) -> Unit = {},
    floatingBubbleShowSpeed: Boolean = true,
    onSetFloatingBubbleShowSpeed: (Boolean) -> Unit = {},
    floatingBubbleSpeedMode: FloatingBubbleSpeedMode = FloatingBubbleSpeedMode.DOWNLOAD_ONLY,
    onSetFloatingBubbleSpeedMode: (FloatingBubbleSpeedMode) -> Unit = {},
    floatingBubbleSpeedTextSize: FloatingBubbleSpeedTextSize = FloatingBubbleSpeedTextSize.SMALL,
    onSetFloatingBubbleSpeedTextSize: (FloatingBubbleSpeedTextSize) -> Unit = {},
    dongleMacState: DongleMacUiState = DongleMacUiState(),
    onRandomiseDongleMac: () -> Unit = {},
    onRestoreOriginalDongleMac: () -> Unit = {},
    onSetChangeMacOnEveryConnect: (Boolean) -> Unit = {},
    wpsEnabled: Boolean = false,
    onSetWpsEnabled: (Boolean) -> Unit = {},
    onOpenVpnModePage: () -> Unit = {},
    updateState: UpdateUiState = UpdateUiState(),
    onCheckUpdatesNow: () -> Unit = {},
    onSetAutoUpdate: (Boolean) -> Unit = {},
    onOpenUpdateDialog: () -> Unit = {},
    onDismissUpdateNotice: () -> Unit = {},
    onClearUpdateCache: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isIgnoringBatteryOpt by remember {
        mutableStateOf(readIsIgnoringBatteryOptimizations(context))
    }
    var hasNotificationPermission by remember {
        mutableStateOf(readNotificationPermissionGranted(context))
    }
    var hasOverlayPermission by remember {
        mutableStateOf(FloatingSignalBubbleManager.canDrawOverlays(context))
    }
    val isXiaomiDevice = remember { FloatingSignalBubbleManager.isXiaomiOrHyperOs() }

    val notificationPermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasNotificationPermission = granted || readNotificationPermissionGranted(context)
        if (!hasNotificationPermission) {
            onShowMessage("Notification permission denied. Enable notifications in App Settings.")
        }
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoringBatteryOpt = readIsIgnoringBatteryOptimizations(context)
                hasNotificationPermission = readNotificationPermissionGranted(context)
                hasOverlayPermission = FloatingSignalBubbleManager.canDrawOverlays(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val openOverlayPermissionSettings: () -> Unit = {
        val launched = runCatching {
            context.startActivity(FloatingSignalBubbleManager.buildOverlayPermissionIntent(context))
        }.isSuccess
        if (!launched) {
            onShowMessage("Unable to open 'Display over other apps' settings on this device.")
        }
    }

    val openMiuiPopupSettings: () -> Unit = {
        val intent = FloatingSignalBubbleManager.buildMiuiPopupPermissionIntent(context)
        val launched = intent != null && runCatching { context.startActivity(intent) }.isSuccess
        if (!launched) {
            openAppSettingsFallback(context, onShowMessage)
        }
    }

    val openBatteryOptimizationSettings: () -> Unit = {
        val packageUri = Uri.parse("package:${context.packageName}")
        val requestIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
        val launched = runCatching {
            context.startActivity(requestIntent)
        }.isSuccess
        if (!launched) {
            val fallbackLaunched = runCatching {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }.isSuccess
            if (!fallbackLaunched) {
                onShowMessage("Unable to open Battery Optimization settings on this device.")
            }
        }
    }

    val openAppSettings: () -> Unit = {
        val packageUri = Uri.parse("package:${context.packageName}")
        val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
        val launched = runCatching {
            context.startActivity(appDetailsIntent)
        }.isSuccess
        if (!launched) {
            onShowMessage("Unable to open App Settings on this device.")
        }
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .testTag("settings_screen"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 640.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.title_settings),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                )

                // Card 1: Background persistence + Battery optimization + App Settings
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.PowerSettingsNew,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.label_keep_running_in_background),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.subtitle_keep_running_in_background),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = keepRunningInBackground,
                                onCheckedChange = onSetKeepRunningInBackground,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_keep_running_switch"),
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isIgnoringBatteryOpt) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = if (isIgnoringBatteryOpt) {
                                        Icons.Rounded.CheckCircle
                                    } else {
                                        Icons.Rounded.BatteryChargingFull
                                    },
                                    contentDescription = null,
                                    tint = if (isIgnoringBatteryOpt) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    },
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    text = if (isIgnoringBatteryOpt) {
                                        "Battery optimization: Unrestricted (allowed to run in background)"
                                    } else {
                                        "Battery optimization: Restricted by system (tap below to exempt)"
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isIgnoringBatteryOpt) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    },
                                )
                            }
                        }

                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = openBatteryOptimizationSettings,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_battery_opt_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.BatteryChargingFull,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(end = 8.dp)
                                        .size(18.dp),
                                )
                                Text(stringResource(R.string.action_disable_battery_optimization))
                            }

                            OutlinedButton(
                                onClick = openAppSettings,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_app_settings_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Settings,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(end = 8.dp)
                                        .size(18.dp),
                                )
                                Text(stringResource(R.string.action_app_settings))
                            }
                        }
                    }
                }

                // Card 1a: Floating Signal Bubble
                GlassCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_floating_bubble_card"),
                    shape = RoundedCornerShape(16.dp),
                    accentBorderColor = if (floatingSignalBubbleEnabled && hasOverlayPermission) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    accentBorderAlpha = if (floatingSignalBubbleEnabled) 0.55f else 0.34f,
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SignalWifi4Bar,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.label_floating_signal_bubble),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.subtitle_floating_signal_bubble),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = floatingSignalBubbleEnabled,
                                onCheckedChange = { wantEnabled ->
                                    onSetFloatingSignalBubbleEnabled(wantEnabled)
                                    if (wantEnabled && !FloatingSignalBubbleManager.canDrawOverlays(context)) {
                                        onShowMessage("Enable 'Display over other apps' for USB Switcher to show the floating signal bubble.")
                                        openOverlayPermissionSettings()
                                    }
                                },
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_floating_bubble_switch"),
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (hasOverlayPermission) {
                                MaterialTheme.colorScheme.tertiaryContainer
                            } else {
                                MaterialTheme.colorScheme.secondaryContainer
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = if (hasOverlayPermission) {
                                        Icons.Rounded.CheckCircle
                                    } else {
                                        Icons.Rounded.Layers
                                    },
                                    contentDescription = null,
                                    tint = if (hasOverlayPermission) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    },
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    text = if (hasOverlayPermission) {
                                        stringResource(R.string.status_overlay_permission_granted)
                                    } else {
                                        stringResource(R.string.status_overlay_permission_missing)
                                    },
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (hasOverlayPermission) {
                                        MaterialTheme.colorScheme.onTertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSecondaryContainer
                                    },
                                )
                            }
                        }

                        if (!hasOverlayPermission) {
                            Button(
                                onClick = openOverlayPermissionSettings,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_grant_overlay_button"),
                            ) {
                                Text(stringResource(R.string.action_allow_display_over_apps))
                            }
                        }

                        if (isXiaomiDevice) {
                            GlassSurface(
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Text(
                                        text = stringResource(R.string.body_xiaomi_popup_hint),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    OutlinedButton(
                                        onClick = openMiuiPopupSettings,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .minimumInteractiveComponentSize()
                                            .testTag("settings_miui_popup_button"),
                                    ) {
                                        Text(stringResource(R.string.action_xiaomi_popup_permission))
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                        // Bubble size slider (live update 40–120 dp)
                        val clampedBubbleSizeDp = FloatingBubblePolicy.clampSizeDp(floatingBubbleSizeDp)
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = stringResource(R.string.label_bubble_size),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "$clampedBubbleSizeDp dp",
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontFamily = JetBrainsMonoFontFamily,
                                    ),
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.testTag("settings_bubble_size_value"),
                                )
                            }
                            Slider(
                                value = clampedBubbleSizeDp.toFloat(),
                                onValueChange = { raw ->
                                    onSetFloatingBubbleSizeDp(FloatingBubblePolicy.clampSizeDp(raw.roundToInt()))
                                },
                                valueRange = FloatingBubblePolicy.MIN_SIZE_DP.toFloat()..FloatingBubblePolicy.MAX_SIZE_DP.toFloat(),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("settings_bubble_size_slider"),
                            )
                        }

                        // Extensible icon style picker with live Canvas preview
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.label_bubble_icon_style),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                FloatingBubbleStyle.ALL_STYLES.forEach { style ->
                                    val selected = style == floatingBubbleStyle
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                                        } else {
                                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
                                        },
                                        border = BorderStroke(
                                            width = if (selected) 1.5.dp else 1.dp,
                                            color = if (selected) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                                            },
                                        ),
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .clickable { onSetFloatingBubbleStyle(style) }
                                            .testTag("settings_bubble_style_${style.id}"),
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            BubbleStyleMiniPreview(
                                                style = style,
                                                activeColor = if (selected) {
                                                    Color(0xFF4ADE80)
                                                } else {
                                                    MaterialTheme.colorScheme.primary
                                                },
                                                modifier = Modifier.size(26.dp),
                                            )
                                            Text(
                                                text = style.label,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (selected) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        // Visibility mode picker
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.label_bubble_visibility_mode),
                                style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            FloatingBubbleVisibilityMode.ALL_MODES.forEach { mode ->
                                val selected = mode == floatingBubbleVisibilityMode
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f)
                                    },
                                    border = BorderStroke(
                                        width = if (selected) 1.dp else 0.5.dp,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.primary.copy(alpha = 0.65f)
                                        } else {
                                            MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)
                                        },
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .minimumInteractiveComponentSize()
                                        .clickable { onSetFloatingBubbleVisibilityMode(mode) }
                                        .testTag("settings_bubble_mode_${mode.id}"),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        RadioButton(
                                            selected = selected,
                                            onClick = { onSetFloatingBubbleVisibilityMode(mode) },
                                        )
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(1.dp),
                                        ) {
                                            Text(
                                                text = mode.label,
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                                color = MaterialTheme.colorScheme.onSurface,
                                            )
                                            Text(
                                                text = mode.description,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                        // Live speed readout controls for floating signal bubble
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.label_bubble_show_speed),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "Auto KB/s or Mbps beside the signal icon.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = floatingBubbleShowSpeed,
                                onCheckedChange = onSetFloatingBubbleShowSpeed,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_bubble_show_speed_switch"),
                            )
                        }

                        if (floatingBubbleShowSpeed) {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.label_bubble_speed_mode),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    FloatingBubbleSpeedMode.ALL_MODES.forEach { speedMode ->
                                        val selected = speedMode == floatingBubbleSpeedMode
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = if (selected) {
                                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                                            } else {
                                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
                                            },
                                            border = BorderStroke(
                                                width = if (selected) 1.5.dp else 1.dp,
                                                color = if (selected) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                                                },
                                            ),
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clickable { onSetFloatingBubbleSpeedMode(speedMode) }
                                                .testTag("settings_bubble_speed_mode_${speedMode.id}"),
                                        ) {
                                            Text(
                                                text = speedMode.label,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (selected) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                },
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                            )
                                        }
                                    }
                                }
                            }

                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.label_bubble_speed_text_size),
                                    style = MaterialTheme.typography.labelLarge,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    FloatingBubbleSpeedTextSize.ALL_SIZES.forEach { textSize ->
                                        val selected = textSize == floatingBubbleSpeedTextSize
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = if (selected) {
                                                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f)
                                            } else {
                                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f)
                                            },
                                            border = BorderStroke(
                                                width = if (selected) 1.5.dp else 1.dp,
                                                color = if (selected) {
                                                    MaterialTheme.colorScheme.primary
                                                } else {
                                                    MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                                                },
                                            ),
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .clickable { onSetFloatingBubbleSpeedTextSize(textSize) }
                                                .testTag("settings_bubble_speed_text_size_${textSize.id}"),
                                        ) {
                                            Text(
                                                text = textSize.label,
                                                style = MaterialTheme.typography.labelMedium,
                                                color = if (selected) {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onSurface
                                                },
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Card 1a1: MT7601U Dongle MAC Address
                GlassCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_mac_address_card"),
                    shape = RoundedCornerShape(16.dp),
                    accentBorderColor = if (dongleMacState.isRandomised) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.outlineVariant
                    },
                    accentBorderAlpha = if (dongleMacState.isRandomised) 0.55f else 0.30f,
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shuffle,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.title_mac_address),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = DongleMacManager.PHONE_MAC_UNCHANGED_NOTE,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(999.dp),
                                color = if (dongleMacState.isRandomised) {
                                    MaterialTheme.colorScheme.primaryContainer
                                } else {
                                    MaterialTheme.colorScheme.surfaceVariant
                                },
                                modifier = Modifier.testTag("settings_mac_mode_badge"),
                            ) {
                                Text(
                                    text = stringResource(
                                        if (dongleMacState.isRandomised) {
                                            R.string.badge_mac_randomised
                                        } else {
                                            R.string.badge_mac_factory
                                        },
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (dongleMacState.isRandomised) {
                                        MaterialTheme.colorScheme.onPrimaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }

                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.48f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = stringResource(R.string.label_active_dongle_mac),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = dongleMacState.activeMac ?: "Read after plugging in dongle",
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontFamily = JetBrainsMonoFontFamily,
                                            fontWeight = FontWeight.SemiBold,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.testTag("settings_active_mac_text"),
                                    )
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = stringResource(R.string.label_factory_eeprom_mac),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = dongleMacState.factoryMac ?: "Read after plugging in dongle",
                                        style = MaterialTheme.typography.bodySmall.copy(
                                            fontFamily = JetBrainsMonoFontFamily,
                                        ),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.testTag("settings_factory_mac_text"),
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.label_change_mac_every_connect),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.subtitle_change_mac_every_connect),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = dongleMacState.changeOnEveryConnect,
                                onCheckedChange = onSetChangeMacOnEveryConnect,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_change_mac_on_connect_switch"),
                            )
                        }

                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = onRandomiseDongleMac,
                                enabled = !dongleMacState.isApplyingToChip,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_randomise_mac_button"),
                            ) {
                                if (dongleMacState.isApplyingToChip) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier
                                            .padding(end = 8.dp)
                                            .size(16.dp),
                                    )
                                } else {
                                    Icon(
                                        imageVector = Icons.Rounded.Shuffle,
                                        contentDescription = null,
                                        modifier = Modifier
                                            .padding(end = 6.dp)
                                            .size(18.dp),
                                    )
                                }
                                Text(stringResource(R.string.action_randomise_mac))
                            }
                            OutlinedButton(
                                onClick = onRestoreOriginalDongleMac,
                                enabled = dongleMacState.isRandomised && !dongleMacState.isApplyingToChip,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_restore_mac_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.Restore,
                                    contentDescription = null,
                                    modifier = Modifier
                                        .padding(end = 6.dp)
                                        .size(18.dp),
                                )
                                Text(stringResource(R.string.action_restore_original_mac))
                            }
                        }

                        AnimatedVisibility(visible = !dongleMacState.statusNotice.isNullOrBlank()) {
                            val noticeText = dongleMacState.statusNotice.orEmpty()
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = if (dongleMacState.pendingApplyOnNextConnect) {
                                    MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.72f)
                                } else {
                                    MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f)
                                },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("settings_mac_notice_box"),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Info,
                                        contentDescription = null,
                                        tint = if (dongleMacState.pendingApplyOnNextConnect) {
                                            MaterialTheme.colorScheme.onTertiaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        },
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Text(
                                        text = noticeText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (dongleMacState.pendingApplyOnNextConnect) {
                                            MaterialTheme.colorScheme.onTertiaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onSecondaryContainer
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                // Card 1a1: WPS preference toggle (enrollment is not active yet in v1.50)
                GlassCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_wps_card"),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SignalWifi4Bar,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.title_wps_settings),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.label_wps_toggle),
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = FontWeight.Medium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = stringResource(R.string.subtitle_wps_settings),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = wpsEnabled,
                                onCheckedChange = onSetWpsEnabled,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_wps_switch"),
                            )
                        }
                    }
                }

                // Card 1a2: Unsafe-Site Blocking & Standalone VPN Mode summary
                val domainState by DomainFilter.snapshot.collectAsStateWithLifecycle()
                val blocklistSnap by BlocklistManager.state.collectAsStateWithLifecycle()
                val lastUpdatedText = remember(blocklistSnap.lastGlobalUpdateMs) {
                    val ts = blocklistSnap.lastGlobalUpdateMs
                    if (ts != null && ts > 0L) {
                        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ts))
                    } else {
                        "Not updated yet"
                    }
                }
                GlassCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_domain_filter_card"),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = "Unsafe-Site Blocking",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "Today: ${domainState.blockedToday} · Total: ${domainState.blockedTotal} · Lists: $lastUpdatedText",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Switch(
                                checked = domainState.enabled,
                                onCheckedChange = { enabled ->
                                    DomainFilter.setEnabled(enabled, context)
                                },
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_domain_filter_switch"),
                            )
                        }
                        Text(
                            text = DomainFilter.HONEST_LIMITATION_NOTICE,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        OutlinedButton(
                            onClick = onOpenVpnModePage,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_open_vpn_mode_button"),
                        ) {
                            Text("Open VPN Mode & Blocklists")
                        }
                    }
                }

                // Card 1b: App Updates (Dual-Repo GitHub Releases)
                GlassCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_updates_card"),
                    shape = RoundedCornerShape(16.dp),
                    accentBorderColor = if (updateState.updateAvailable) {
                        MaterialTheme.colorScheme.tertiary
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                    accentBorderAlpha = if (updateState.updateAvailable) 0.65f else 0.36f,
                ) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.SystemUpdate,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(24.dp),
                            )
                            Column(
                                modifier = Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.title_app_updates),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = "v${BuildConfig.VERSION_NAME} (code ${BuildConfig.VERSION_CODE}) · ${GitHubRepoConfig.PRIMARY_REPO}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.label_auto_update_enabled),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f).padding(end = 12.dp),
                            )
                            Switch(
                                checked = updateState.autoCheckEnabled,
                                onCheckedChange = onSetAutoUpdate,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_auto_update_switch"),
                            )
                        }

                        GlassSurface(
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            val hasVisibleError = updateState.errorKind != UpdateErrorKind.NONE && !updateState.isNoticeDismissed
                            val statusText = when {
                                updateState.updateAvailable ->
                                    "Update available v${updateState.cleanVersionLabel ?: updateState.releaseTag ?: "New"} (${updateState.sourceRepo ?: GitHubRepoConfig.PRIMARY_REPO})"
                                updateState.isRateLimited -> {
                                    val mins = GitHubRepoConfig.formatRateLimitRemainingMinutes(updateState.rateLimitResetUntilMs)
                                    if (mins > 0L) "Too many checks. Will check again in $mins min" else updateState.statusMessage ?: "Too many checks. Will check again shortly."
                                }
                                updateState.errorKind == UpdateErrorKind.NONE && !updateState.updatedToVersionLabel.isNullOrBlank() ->
                                    "Updated to ${updateState.updatedToVersionLabel}"
                                updateState.errorKind != UpdateErrorKind.NONE && updateState.isNoticeDismissed ->
                                    "Tap Check app updates to check ${GitHubRepoConfig.PRIMARY_REPO}."
                                !updateState.statusMessage.isNullOrBlank() -> updateState.statusMessage
                                else -> "Tap Check app updates to check ${GitHubRepoConfig.PRIMARY_REPO}."
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 12.dp, top = 4.dp, bottom = 4.dp, end = if (hasVisibleError) 4.dp else 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Text(
                                    text = statusText,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    color = when {
                                        hasVisibleError -> MaterialTheme.colorScheme.error
                                        updateState.isRateLimited -> Color(0xFFFFC107)
                                        updateState.updateAvailable ||
                                            (updateState.errorKind == UpdateErrorKind.NONE && !updateState.updatedToVersionLabel.isNullOrBlank()) ->
                                            MaterialTheme.colorScheme.tertiary
                                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(vertical = 6.dp),
                                )
                                if (hasVisibleError) {
                                    IconButton(
                                        onClick = onDismissUpdateNotice,
                                        modifier = Modifier
                                            .minimumInteractiveComponentSize()
                                            .testTag("settings_dismiss_update_notice"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Close,
                                            contentDescription = "Dismiss update notice",
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = onCheckUpdatesNow,
                                enabled = !updateState.isChecking && !updateState.isDownloadingApk && !updateState.isInstallingApk,
                                modifier = Modifier
                                    .weight(1f)
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_check_updates_button"),
                            ) {
                                if (updateState.isChecking) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(16.dp),
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                    )
                                } else {
                                    Text(stringResource(R.string.action_updates))
                                }
                            }
                            OutlinedButton(
                                onClick = onOpenUpdateDialog,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_open_updater_button"),
                            ) {
                                Text(
                                    if (updateState.updateAvailable) {
                                        "Update available"
                                    } else {
                                        "Details"
                                    },
                                )
                            }
                        }

                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = stringResource(R.string.label_update_apk_cache),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Text(
                                    text = ApkUpdateInstaller.formatCacheSizeBytes(updateState.updateCacheSizeBytes),
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = JetBrainsMonoFontFamily,
                                    ),
                                    color = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.testTag("settings_update_cache_size"),
                                )
                            }
                            TextButton(
                                onClick = onClearUpdateCache,
                                enabled = !updateState.isDownloadingApk && !updateState.isInstallingApk,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("settings_clear_update_cache_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.DeleteSweep,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = stringResource(R.string.action_clear),
                                    modifier = Modifier.padding(start = 4.dp),
                                )
                            }
                        }
                    }
                }

                // Card 2: Runtime Notification Permission (Android 13+)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    GlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.NotificationsActive,
                                    contentDescription = null,
                                    tint = if (hasNotificationPermission) {
                                        MaterialTheme.colorScheme.tertiary
                                    } else {
                                        MaterialTheme.colorScheme.error
                                    },
                                    modifier = Modifier.size(22.dp),
                                )
                                Text(
                                    text = stringResource(R.string.title_notification_permission),
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                            }
                            Text(
                                text = stringResource(
                                    if (hasNotificationPermission) {
                                        R.string.body_notification_permission_granted
                                    } else {
                                        R.string.body_notification_permission_denied
                                    },
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (!hasNotificationPermission) {
                                Button(
                                    onClick = {
                                        notificationPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .minimumInteractiveComponentSize()
                                        .testTag("settings_grant_notifications_button"),
                                ) {
                                    Text(stringResource(R.string.action_grant_notification_permission))
                                }
                            }
                        }
                    }
                }

                // Card 3: Xiaomi / MIUI / HyperOS Autostart & Battery Saver hint
                GlassCard(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("settings_xiaomi_hint_card"),
                    shape = RoundedCornerShape(16.dp),
                    accentBorderAlpha = 0.28f,
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.Top,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp),
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = stringResource(R.string.title_xiaomi_miui_hint),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = stringResource(R.string.body_xiaomi_miui_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun openAppSettingsFallback(context: Context, onShowMessage: (String) -> Unit) {
    val packageUri = Uri.parse("package:${context.packageName}")
    val appDetailsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri)
    if (runCatching { context.startActivity(appDetailsIntent) }.isFailure) {
        onShowMessage("Unable to open App Settings on this device.")
    }
}

private fun readIsIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(false)
}

private fun readNotificationPermissionGranted(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}

@Composable
private fun BubbleStyleMiniPreview(
    style: FloatingBubbleStyle,
    activeColor: Color,
    modifier: Modifier = Modifier,
) {
    val trackColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.2f)
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        val cy = h / 2f
        when (style) {
            FloatingBubbleStyle.BARS -> {
                val barW = w * 0.14f
                val gap = w * 0.08f
                val startX = (w - (4 * barW + 3 * gap)) / 2f
                val heights = listOf(0.28f, 0.48f, 0.68f, 0.88f)
                heights.forEachIndexed { idx, frac ->
                    val bh = h * frac * 0.8f
                    val x = startX + idx * (barW + gap)
                    val y = h * 0.9f - bh
                    drawRoundRect(
                        color = if (idx < 3) activeColor else trackColor,
                        topLeft = Offset(x, y),
                        size = Size(barW, bh),
                        cornerRadius = CornerRadius(barW / 2f, barW / 2f),
                    )
                }
            }
            FloatingBubbleStyle.ARC_GAUGE -> {
                val stroke = w * 0.13f
                val inset = stroke * 0.8f
                val arcSize = Size(w - inset * 2f, h - inset * 2f)
                drawArc(
                    color = trackColor,
                    startAngle = 140f,
                    sweepAngle = 260f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                drawArc(
                    color = activeColor,
                    startAngle = 140f,
                    sweepAngle = 195f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
            FloatingBubbleStyle.WIFI_FILL -> {
                val stroke = w * 0.1f
                val radii = listOf(w * 0.44f, w * 0.30f, w * 0.17f)
                radii.forEachIndexed { idx, r ->
                    drawArc(
                        color = if (idx == 0) trackColor else activeColor,
                        startAngle = 225f,
                        sweepAngle = 90f,
                        useCenter = false,
                        topLeft = Offset(cx - r, h * 0.82f - r),
                        size = Size(r * 2f, r * 2f),
                        style = Stroke(width = stroke, cap = StrokeCap.Round),
                    )
                }
                drawCircle(
                    color = activeColor,
                    radius = w * 0.08f,
                    center = Offset(cx, h * 0.8f),
                )
            }
            FloatingBubbleStyle.DOT_NUMBER -> {
                drawCircle(
                    color = activeColor,
                    radius = w * 0.16f,
                    center = Offset(cx - w * 0.24f, cy),
                )
                drawRoundRect(
                    color = activeColor.copy(alpha = 0.85f),
                    topLeft = Offset(cx + w * 0.02f, cy - h * 0.12f),
                    size = Size(w * 0.34f, h * 0.24f),
                    cornerRadius = CornerRadius(h * 0.08f, h * 0.08f),
                )
            }
            FloatingBubbleStyle.NUMBER_ONLY -> {
                drawRoundRect(
                    color = trackColor,
                    topLeft = Offset(w * 0.08f, h * 0.18f),
                    size = Size(w * 0.84f, h * 0.64f),
                    cornerRadius = CornerRadius(h * 0.22f, h * 0.22f),
                )
                drawRoundRect(
                    color = activeColor,
                    topLeft = Offset(w * 0.22f, h * 0.4f),
                    size = Size(w * 0.56f, h * 0.2f),
                    cornerRadius = CornerRadius(h * 0.08f, h * 0.08f),
                )
            }
        }
    }
}

