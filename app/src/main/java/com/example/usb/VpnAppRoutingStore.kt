package com.example.usb

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

enum class VpnAppRoutingMode {
    ALL_APPS,
    SELECTED_APPS_ONLY,
}

data class InstalledAppItem(
    val packageName: String,
    val appName: String,
    val uid: Int,
    val isSelfApp: Boolean,
    val routesThroughDongle: Boolean,
)

data class VpnRoutingDirectives(
    val mode: VpnAppRoutingMode,
    val allowedPackages: List<String> = emptyList(),
    val disallowedPackages: List<String> = emptyList(),
)

data class VpnAppRoutingUiState(
    val mode: VpnAppRoutingMode = VpnAppRoutingMode.ALL_APPS,
    val bypassedPackages: Set<String> = emptySet(),
    val selectedPackages: Set<String> = emptySet(),
    val installedApps: List<InstalledAppItem> = emptyList(),
    val needsReconnectToApply: Boolean = false,
)

/**
 * Pure-JVM policy engine computing per-app VpnService split-tunnel directives.
 */
object VpnAppRoutingPolicy {

    fun isPackageRoutedThroughDongle(
        packageName: String,
        mode: VpnAppRoutingMode,
        bypassedPackages: Set<String>,
        selectedPackages: Set<String>,
        selfPackageName: String,
    ): Boolean {
        if (packageName == selfPackageName) return true
        return when (mode) {
            VpnAppRoutingMode.ALL_APPS -> packageName !in bypassedPackages
            VpnAppRoutingMode.SELECTED_APPS_ONLY -> packageName in selectedPackages
        }
    }

    /**
     * Resolves allow/disallow package lists for VpnService.Builder.
     * In ALL_APPS mode with no bypassed packages, returns both lists empty so the VPN builder
     * preserves default all-traffic routing without touching per-app filters.
     */
    fun resolveDirectives(
        mode: VpnAppRoutingMode,
        bypassedPackages: Set<String>,
        selectedPackages: Set<String>,
        installedPackages: Set<String>,
        selfPackageName: String,
    ): VpnRoutingDirectives {
        return when (mode) {
            VpnAppRoutingMode.ALL_APPS -> {
                if (bypassedPackages.isEmpty()) {
                    VpnRoutingDirectives(mode = mode)
                } else {
                    val disallowed = bypassedPackages
                        .asSequence()
                        .filter { it.isNotBlank() && it != selfPackageName && it in installedPackages }
                        .distinct()
                        .sorted()
                        .toList()
                    VpnRoutingDirectives(
                        mode = mode,
                        disallowedPackages = disallowed,
                    )
                }
            }
            VpnAppRoutingMode.SELECTED_APPS_ONLY -> {
                val allowed = (selectedPackages + selfPackageName)
                    .asSequence()
                    .filter { it.isNotBlank() && it in installedPackages }
                    .distinct()
                    .sorted()
                    .toList()
                if (allowed.isNotEmpty()) {
                    VpnRoutingDirectives(
                        mode = mode,
                        allowedPackages = allowed,
                    )
                } else {
                    val disallowed = installedPackages
                        .asSequence()
                        .filter { it.isNotBlank() && it != selfPackageName }
                        .distinct()
                        .sorted()
                        .toList()
                    VpnRoutingDirectives(
                        mode = mode,
                        disallowedPackages = disallowed,
                    )
                }
            }
        }
    }

    fun signatureFor(
        mode: VpnAppRoutingMode,
        bypassedPackages: Set<String>,
        selectedPackages: Set<String>,
    ): String {
        val bp = bypassedPackages.sorted().joinToString(",")
        val sel = selectedPackages.sorted().joinToString(",")
        return "${mode.name}|bp=$bp|sel=$sel"
    }
}

object VpnAppRoutingStore {

    private const val PREFS_NAME = "mt7601u_vpn_app_routing_prefs"
    private const val KEY_MODE = "routing_mode"
    private const val KEY_BYPASSED_PACKAGES = "bypassed_packages"
    private const val KEY_SELECTED_PACKAGES = "selected_packages"

    @Volatile
    private var appliedSignatureWhileVpnActive: String? = null

    fun getMode(context: Context): VpnAppRoutingMode {
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MODE, VpnAppRoutingMode.ALL_APPS.name)
        return runCatching { VpnAppRoutingMode.valueOf(raw ?: VpnAppRoutingMode.ALL_APPS.name) }
            .getOrDefault(VpnAppRoutingMode.ALL_APPS)
    }

    fun setMode(context: Context, mode: VpnAppRoutingMode) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, mode.name)
            .apply()
    }

    fun getBypassedPackages(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_BYPASSED_PACKAGES, emptySet())
            ?.toSet()
            ?: emptySet()

    fun getSelectedPackages(context: Context): Set<String> =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getStringSet(KEY_SELECTED_PACKAGES, emptySet())
            ?.toSet()
            ?: emptySet()

    fun setAppRoutedThroughDongle(
        context: Context,
        packageName: String,
        routeThroughDongle: Boolean,
    ) {
        val clean = packageName.trim()
        if (clean.isEmpty() || clean == context.packageName) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        when (getMode(context)) {
            VpnAppRoutingMode.ALL_APPS -> {
                val updated = getBypassedPackages(context).toMutableSet()
                if (routeThroughDongle) {
                    updated.remove(clean)
                } else {
                    updated.add(clean)
                }
                prefs.edit().putStringSet(KEY_BYPASSED_PACKAGES, updated).apply()
            }
            VpnAppRoutingMode.SELECTED_APPS_ONLY -> {
                val updated = getSelectedPackages(context).toMutableSet()
                if (routeThroughDongle) {
                    updated.add(clean)
                } else {
                    updated.remove(clean)
                }
                prefs.edit().putStringSet(KEY_SELECTED_PACKAGES, updated).apply()
            }
        }
    }

    fun resetRoutingDefaults(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MODE, VpnAppRoutingMode.ALL_APPS.name)
            .putStringSet(KEY_BYPASSED_PACKAGES, emptySet())
            .putStringSet(KEY_SELECTED_PACKAGES, emptySet())
            .apply()
    }

    fun queryInstalledLaunchableApps(context: Context): List<InstalledAppItem> {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolveInfos = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcherIntent, PackageManager.ResolveInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcherIntent, 0)
            }
        }.getOrDefault(emptyList())

        val mode = getMode(context)
        val bypassed = getBypassedPackages(context)
        val selected = getSelectedPackages(context)
        val selfPkg = context.packageName

        val seen = linkedMapOf<String, InstalledAppItem>()
        for (ri in resolveInfos) {
            val appInfo = ri.activityInfo?.applicationInfo ?: continue
            val pkg = appInfo.packageName ?: continue
            if (seen.containsKey(pkg)) continue
            val label = runCatching { ri.loadLabel(pm)?.toString() }.getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: pkg
            seen[pkg] = InstalledAppItem(
                packageName = pkg,
                appName = label,
                uid = appInfo.uid,
                isSelfApp = pkg == selfPkg,
                routesThroughDongle = VpnAppRoutingPolicy.isPackageRoutedThroughDongle(
                    packageName = pkg,
                    mode = mode,
                    bypassedPackages = bypassed,
                    selectedPackages = selected,
                    selfPackageName = selfPkg,
                ),
            )
        }
        return seen.values.sortedWith(
            compareByDescending<InstalledAppItem> { it.isSelfApp }
                .thenBy { it.appName.lowercase() },
        )
    }

    fun resolveDirectivesForVpnBuilder(context: Context): VpnRoutingDirectives {
        val mode = getMode(context)
        val bypassed = getBypassedPackages(context)
        val selected = getSelectedPackages(context)
        val installed = queryInstalledLaunchableApps(context).map { it.packageName }.toSet() + context.packageName
        return VpnAppRoutingPolicy.resolveDirectives(
            mode = mode,
            bypassedPackages = bypassed,
            selectedPackages = selected,
            installedPackages = installed,
            selfPackageName = context.packageName,
        )
    }

    fun markAppliedInActiveVpn(context: Context) {
        appliedSignatureWhileVpnActive = currentSignature(context)
    }

    fun clearAppliedVpnSignature() {
        appliedSignatureWhileVpnActive = null
    }

    fun currentSignature(context: Context): String =
        VpnAppRoutingPolicy.signatureFor(
            mode = getMode(context),
            bypassedPackages = getBypassedPackages(context),
            selectedPackages = getSelectedPackages(context),
        )

    fun needsReconnectToApply(context: Context, vpnActive: Boolean): Boolean {
        if (!vpnActive) return false
        val applied = appliedSignatureWhileVpnActive ?: return false
        return applied != currentSignature(context)
    }

    fun loadUiState(context: Context, vpnActive: Boolean): VpnAppRoutingUiState {
        return VpnAppRoutingUiState(
            mode = getMode(context),
            bypassedPackages = getBypassedPackages(context),
            selectedPackages = getSelectedPackages(context),
            installedApps = queryInstalledLaunchableApps(context),
            needsReconnectToApply = needsReconnectToApply(context, vpnActive),
        )
    }
}
