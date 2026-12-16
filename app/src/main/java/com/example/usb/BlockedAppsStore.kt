package com.example.usb

import android.content.Context
import android.content.pm.PackageManager
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure-JVM testable policy helpers for per-app blocking and self-app protection.
 */
object BlockedAppsPolicy {

    const val PREFS_NAME = "mt7601u_blocked_apps_prefs"
    const val KEY_BLOCKED_PACKAGES = "blocked_packages"

    fun isSelfApp(
        uid: Int,
        packageName: String?,
        selfUid: Int,
        selfPackageName: String,
    ): Boolean {
        if (selfUid >= 0 && uid == selfUid) return true
        val cleanPkg = packageName?.trim().orEmpty()
        return cleanPkg.isNotEmpty() && selfPackageName.isNotEmpty() && cleanPkg == selfPackageName
    }

    fun sanitizeBlockedPackages(
        raw: Set<String>?,
        selfPackageName: String,
    ): Set<String> {
        if (raw.isNullOrEmpty()) return emptySet()
        return raw.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != selfPackageName }
            .toSortedSet()
    }

    fun resolveBlockedPackageChange(
        currentBlocked: Set<String>,
        packageName: String,
        uid: Int?,
        blocked: Boolean,
        selfUid: Int,
        selfPackageName: String,
    ): Set<String> {
        val cleanPkg = packageName.trim()
        if (cleanPkg.isEmpty()) return currentBlocked
        if (blocked && isSelfApp(uid ?: -1, cleanPkg, selfUid, selfPackageName)) {
            return currentBlocked
        }
        return if (blocked) {
            (currentBlocked + cleanPkg).toSortedSet()
        } else {
            (currentBlocked - cleanPkg).toSortedSet()
        }
    }
}

/**
 * Thread-safe, SharedPreferences-persisted store of blocked app package names and
 * their resolved UIDs for O(1) hot-path TX/RX dropping in [Mt7601uVpnService].
 *
 * Self-app protection: [context.packageName] and [context.applicationInfo.uid] can NEVER be blocked.
 */
object BlockedAppsStore {

    private val lock = Any()
    private val blockedPackageSet = ConcurrentHashMap.newKeySet<String>()
    private val blockedUidSet = ConcurrentHashMap.newKeySet<Int>()
    private val _blockedPackages = MutableStateFlow<Set<String>>(emptySet())
    val blockedPackages: StateFlow<Set<String>> = _blockedPackages.asStateFlow()

    @Volatile
    private var initialized = false
    @Volatile
    private var selfUidCached: Int = -1
    @Volatile
    private var selfPackageCached: String = ""

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val appCtx = context.applicationContext
            selfUidCached = appCtx.applicationInfo?.uid ?: -1
            selfPackageCached = appCtx.packageName.orEmpty()

            val prefs = appCtx.getSharedPreferences(BlockedAppsPolicy.PREFS_NAME, Context.MODE_PRIVATE)
            val savedRaw = prefs.getStringSet(BlockedAppsPolicy.KEY_BLOCKED_PACKAGES, emptySet())
            val sanitized = BlockedAppsPolicy.sanitizeBlockedPackages(savedRaw, selfPackageCached)

            blockedPackageSet.clear()
            blockedPackageSet.addAll(sanitized)
            blockedUidSet.clear()
            resolveBlockedUidsLocked(appCtx.packageManager, sanitized)

            // Clean up legacy/invalid self entry if somehow present
            if (savedRaw != null && savedRaw.size != sanitized.size) {
                prefs.edit()
                    .putStringSet(BlockedAppsPolicy.KEY_BLOCKED_PACKAGES, HashSet(sanitized))
                    .apply()
            }

            _blockedPackages.value = sanitized
            initialized = true
        }
    }

    fun isUidBlockedFast(uid: Int): Boolean {
        if (uid < 0) return false
        val selfUid = selfUidCached
        if (selfUid >= 0 && uid == selfUid) return false
        return blockedUidSet.contains(uid)
    }

    fun isPackageBlocked(packageName: String): Boolean {
        if (packageName.isBlank() || packageName == selfPackageCached) return false
        return blockedPackageSet.contains(packageName)
    }

    fun registerResolvedUid(uid: Int, packageName: String?) {
        if (uid < 0 || packageName.isNullOrBlank()) return
        if (BlockedAppsPolicy.isSelfApp(uid, packageName, selfUidCached, selfPackageCached)) return
        if (blockedPackageSet.contains(packageName)) {
            blockedUidSet.add(uid)
        }
    }

    fun setBlocked(
        context: Context,
        packageName: String,
        uid: Int?,
        blocked: Boolean,
    ): Boolean {
        ensureInitialized(context)
        synchronized(lock) {
            if (blocked && BlockedAppsPolicy.isSelfApp(
                    uid = uid ?: -1,
                    packageName = packageName,
                    selfUid = selfUidCached,
                    selfPackageName = selfPackageCached,
                )
            ) {
                return false
            }

            val updated = BlockedAppsPolicy.resolveBlockedPackageChange(
                currentBlocked = blockedPackageSet.toSet(),
                packageName = packageName,
                uid = uid,
                blocked = blocked,
                selfUid = selfUidCached,
                selfPackageName = selfPackageCached,
            )

            blockedPackageSet.clear()
            blockedPackageSet.addAll(updated)
            if (uid != null && uid >= 0 && uid != selfUidCached) {
                if (blocked) {
                    blockedUidSet.add(uid)
                } else {
                    blockedUidSet.remove(uid)
                }
            }
            if (!blocked) {
                // Re-resolve remaining blocked UIDs cleanly in case multiple packages shared a UID
                blockedUidSet.clear()
                resolveBlockedUidsLocked(context.applicationContext.packageManager, updated)
            }

            persistLocked(context.applicationContext, updated)
            _blockedPackages.value = updated
            return true
        }
    }

    fun unblockAll(context: Context) {
        ensureInitialized(context)
        synchronized(lock) {
            blockedPackageSet.clear()
            blockedUidSet.clear()
            persistLocked(context.applicationContext, emptySet())
            _blockedPackages.value = emptySet()
        }
    }

    fun currentBlockedPackages(context: Context): Set<String> {
        ensureInitialized(context)
        return _blockedPackages.value
    }

    private fun resolveBlockedUidsLocked(pm: PackageManager, packages: Set<String>) {
        for (pkg in packages) {
            if (pkg.startsWith("uid:")) {
                val parsedUid = pkg.removePrefix("uid:").toIntOrNull()
                if (parsedUid != null && parsedUid >= 0 && parsedUid != selfUidCached) {
                    blockedUidSet.add(parsedUid)
                }
                continue
            }
            val resolvedUid = runCatching {
                @Suppress("DEPRECATION")
                pm.getApplicationInfo(pkg, 0).uid
            }.getOrNull()
            if (resolvedUid != null && resolvedUid >= 0 && resolvedUid != selfUidCached) {
                blockedUidSet.add(resolvedUid)
            }
        }
    }

    private fun persistLocked(appCtx: Context, packages: Set<String>) {
        appCtx.getSharedPreferences(BlockedAppsPolicy.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putStringSet(BlockedAppsPolicy.KEY_BLOCKED_PACKAGES, HashSet(packages))
            .apply()
    }
}
