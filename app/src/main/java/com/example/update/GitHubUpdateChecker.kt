package com.example.update

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.BuildConfig
import com.example.usb.FailureDiagnosticsReport
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

enum class UpdateErrorKind {
    NONE,
    OFFLINE,
    RATE_LIMITED,
    HTTP_ERROR,
    NO_RELEASES,
    INSTALLER_PERMISSION,
    DOWNLOAD_FAILED,
    PRECHECK_FAILED,
    INSTALL_FAILED,
}

data class GitHubHttpResponse(
    val code: Int,
    val body: String? = null,
    val rateLimitRemaining: Int? = null,
    val rateLimitResetEpochSec: Long? = null,
    val errorDetail: String? = null,
    val isOfflineOrNetworkError: Boolean = false,
    val etag: String? = null,
    val retryAfterSec: Long? = null,
    val locationHeader: String? = null,
)

fun interface GitHubApiFetcher {
    fun get(url: String): GitHubHttpResponse

    fun getWithHeaders(
        url: String,
        ifNoneMatch: String? = null,
        headOnly: Boolean = false,
    ): GitHubHttpResponse = get(url)
}

data class RateLimitInfo(
    val httpStatusCode: Int,
    val remaining: Int?,
    val resetUntilMs: Long,
    val detail: String,
)

data class CachedUpdateSnapshot(
    val repoFullName: String,
    val remoteIdentifier: String,
    val releaseTag: String,
    val cleanVersionLabel: String,
    val parsedVersionCode: Int?,
    val releaseTitle: String?,
    val releaseNotes: String?,
    val publishedAt: String?,
    val downloadUrl: String,
    val hasDirectApkAsset: Boolean,
    val apkSizeBytes: Long,
    val expectedApkSha256: String?,
    val assetReady: Boolean,
    val workflowRunStatus: String? = null,
    val checkedAtMs: Long,
    val etag: String? = null,
    val sourceLabel: String = "cache",
) {
    fun toSuccessOutcome(
        installedVersionCode: Int,
        installedVersionName: String,
        fromCache: Boolean,
        sourceOverride: String? = null,
    ): GitHubUpdateOutcome.Success {
        val candidate = RemoteReleaseCandidate(
            repoFullName = repoFullName,
            tagName = releaseTag,
            releaseName = releaseTitle,
            releaseNotes = releaseNotes,
            publishedAt = publishedAt,
            parsedVersionCode = parsedVersionCode,
            semverParts = UpdateVersionComparator.parseSemverParts(releaseTag),
            apkDownloadUrl = downloadUrl.takeIf { hasDirectApkAsset },
            htmlUrl = GitHubRepoConfig.RELEASES_URL,
            apkAssetName = null,
            apkSizeBytes = apkSizeBytes,
            expectedApkSha256 = expectedApkSha256,
            assetReady = assetReady,
        )
        val updateAvailable = UpdateVersionComparator.isNewerThanInstalled(
            candidate = candidate,
            installedVersionCode = installedVersionCode,
            installedVersionName = installedVersionName,
        )
        return GitHubUpdateOutcome.Success(
            repoFullName = repoFullName,
            remoteIdentifier = remoteIdentifier,
            releaseTag = releaseTag,
            cleanVersionLabel = cleanVersionLabel,
            parsedVersionCode = parsedVersionCode,
            releaseTitle = releaseTitle,
            releaseNotes = releaseNotes,
            publishedAt = publishedAt,
            downloadUrl = downloadUrl,
            hasDirectApkAsset = hasDirectApkAsset,
            apkSizeBytes = apkSizeBytes,
            expectedApkSha256 = expectedApkSha256,
            updateAvailable = updateAvailable,
            checkedRepos = GitHubRepoConfig.TRACKED_REPOS,
            assetReady = assetReady,
            workflowRunStatus = workflowRunStatus,
            fromCache = fromCache,
            checkedAtMs = checkedAtMs,
            etag = etag,
            sourceLabel = sourceOverride ?: sourceLabel,
        )
    }
}

data class RemoteReleaseCandidate(
    val repoFullName: String,
    val tagName: String,
    val releaseName: String?,
    val releaseNotes: String?,
    val publishedAt: String?,
    val parsedVersionCode: Int?,
    val semverParts: List<Int>,
    val apkDownloadUrl: String?,
    val htmlUrl: String?,
    val apkAssetName: String?,
    val apkSizeBytes: Long,
    val expectedApkSha256: String? = null,
    val sha256AssetUrl: String? = null,
    val assetState: String? = null,
    val assetReady: Boolean = apkDownloadUrl != null && apkSizeBytes > 0L,
) {
    val cleanVersionLabel: String
        get() = tagName.trim().removePrefix("v").removePrefix("V")
}

data class UpdateCooldownState(
    val isComingSoon: Boolean = false,
    val retryCount: Int = 0,
    val untilMs: Long = 0L,
    val remainingSec: Long = 0L,
)

object UpdateCooldownStateMachine {
    const val FIRST_COOLDOWN_MS = 180_000L // 3 minutes
    const val RETRY_COOLDOWN_MS = 300_000L // 5 minutes

    fun durationForAttempt(nextRetryCount: Int): Long =
        if (nextRetryCount <= 1) FIRST_COOLDOWN_MS else RETRY_COOLDOWN_MS

    fun onAssetNotReady(current: UpdateCooldownState, nowMs: Long): UpdateCooldownState {
        val nextCount = current.retryCount + 1
        val durationMs = durationForAttempt(nextCount)
        return UpdateCooldownState(
            isComingSoon = true,
            retryCount = nextCount,
            untilMs = nowMs + durationMs,
            remainingSec = (durationMs + 999L) / 1000L,
        )
    }

    fun onAssetReady(): UpdateCooldownState = UpdateCooldownState()

    /**
     * Returns updated cooldown state and whether the timer expired (caller should auto-recheck).
     */
    fun tick(current: UpdateCooldownState, nowMs: Long): Pair<UpdateCooldownState, Boolean> {
        if (!current.isComingSoon || current.untilMs <= 0L) {
            return current.copy(remainingSec = 0L) to false
        }
        val diffMs = current.untilMs - nowMs
        if (diffMs <= 0L) {
            return current.copy(remainingSec = 0L, untilMs = 0L) to true
        }
        val remSec = (diffMs + 999L) / 1000L
        return current.copy(remainingSec = remSec) to false
    }

    fun formatCountdown(remainingSec: Long): String {
        val safe = remainingSec.coerceAtLeast(0L)
        val min = safe / 60L
        val sec = safe % 60L
        return String.format(Locale.US, "%d:%02d", min, sec)
    }
}

data class CacheCleanupReport(
    val deletedFiles: List<String>,
    val bytesFreed: Long,
)

object UpdateVersionComparator {

    private val VERSION_CODE_REGEX = Regex(
        """(?:versionCode|build(?:\s*number)?|code)\s*[:=#]?\s*(\d+)""",
        RegexOption.IGNORE_CASE,
    )
    private val APK_SHA256_REGEX = Regex(
        """(?:apkSha256|sha256|sha-256)\s*[:=#]?\s*([0-9a-fA-F]{64})""",
        RegexOption.IGNORE_CASE,
    )
    private val SEMVER_PREFIX_REGEX = Regex("""(\d+(?:\.\d+)*)""")

    fun extractVersionCode(tagName: String, releaseName: String?, body: String?): Int? {
        val sources = listOfNotNull(body, releaseName, tagName)
        for (src in sources) {
            val match = VERSION_CODE_REGEX.find(src)
            val code = match?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (code != null && code > 0) return code
        }
        return null
    }

    fun extractPublishedApkSha256(body: String?, assetDigest: String? = null): String? {
        ApkInstallVerifier.normalizeSha256Hex(assetDigest)?.let { return it }
        if (!body.isNullOrBlank()) {
            val match = APK_SHA256_REGEX.find(body)
            val found = match?.groupValues?.getOrNull(1)
            ApkInstallVerifier.normalizeSha256Hex(found)?.let { return it }
        }
        return null
    }

    fun parseSemverParts(versionText: String): List<Int> {
        val stripped = versionText.trim()
            .removePrefix("v")
            .removePrefix("V")
        val match = SEMVER_PREFIX_REGEX.find(stripped) ?: return emptyList()
        return match.groupValues[1]
            .split(".")
            .mapNotNull { it.toIntOrNull() }
    }

    /**
     * Compares two release candidates.
     * Returns > 0 when [a] is newer than [b], < 0 when older, 0 when equal.
     */
    fun compareCandidates(a: RemoteReleaseCandidate, b: RemoteReleaseCandidate): Int {
        val semCmp = compareSemverLists(a.semverParts, b.semverParts)
        if (semCmp != 0) return semCmp

        if (a.parsedVersionCode != null && b.parsedVersionCode != null) {
            val codeCmp = a.parsedVersionCode.compareTo(b.parsedVersionCode)
            if (codeCmp != 0) return codeCmp
        } else if (a.parsedVersionCode != null) {
            return 1
        } else if (b.parsedVersionCode != null) {
            return -1
        }

        val pubA = a.publishedAt.orEmpty()
        val pubB = b.publishedAt.orEmpty()
        if (pubA != pubB) return pubA.compareTo(pubB)

        return 0
    }

    /**
     * Returns true strictly when [candidate] is newer than the installed app.
     */
    fun isNewerThanInstalled(
        candidate: RemoteReleaseCandidate,
        installedVersionCode: Int,
        installedVersionName: String,
    ): Boolean {
        val installedParts = parseSemverParts(installedVersionName)
        if (candidate.semverParts.isNotEmpty() && installedParts.isNotEmpty()) {
            val semCmp = compareSemverLists(candidate.semverParts, installedParts)
            if (semCmp > 0) return true
            if (semCmp < 0) return false
        }
        if (candidate.parsedVersionCode != null) {
            return candidate.parsedVersionCode > installedVersionCode
        }
        return false
    }

    fun compareSemverLists(a: List<Int>, b: List<Int>): Int {
        if (a.isEmpty() && b.isEmpty()) return 0
        if (a.isEmpty()) return -1
        if (b.isEmpty()) return 1
        val maxLen = maxOf(a.size, b.size)
        for (i in 0 until maxLen) {
            val av = a.getOrElse(i) { 0 }
            val bv = b.getOrElse(i) { 0 }
            if (av != bv) return av.compareTo(bv)
        }
        return 0
    }
}

object GitHubRepoConfig {
    const val OWNER = "tohid2025-cell"
    const val REPO = "Wifi-"
    const val PRIMARY_REPO = "tohid2025-cell/Wifi-"
    val TRACKED_REPOS = listOf(PRIMARY_REPO)

    const val REPO_URL = "https://github.com/$OWNER/$REPO"
    const val RELEASES_URL = "https://github.com/$OWNER/$REPO/releases"
    const val UPDATE_JSON_URL = "https://raw.githubusercontent.com/$OWNER/$REPO/main/update.json"
    const val LATEST_RELEASE_REDIRECT_URL = "https://github.com/$OWNER/$REPO/releases/latest"

    const val AUTO_CHECK_CACHE_MS = 30L * 60_000L // 30 minutes
    const val MANUAL_CHECK_MIN_INTERVAL_MS = 2L * 60_000L // 2 minutes
    const val DEFAULT_RATE_LIMIT_COOLDOWN_MS = 45L * 60_000L // 45 minutes fallback

    private const val PREFS_NAME = "usb_switcher_update_prefs"
    private const val KEY_AUTO_CHECK = "auto_check_updates"
    private const val KEY_LAST_SEEN_VERSION_CODE = "last_seen_version_code"
    private const val KEY_PENDING_UPDATE_VERSION_CODE = "pending_update_version_code"
    private const val KEY_UPDATED_BANNER_VERSION = "updated_banner_version"
    private const val KEY_CACHE_REPO = "cache_repo"
    private const val KEY_CACHE_REMOTE_ID = "cache_remote_id"
    private const val KEY_CACHE_TAG = "cache_tag"
    private const val KEY_CACHE_LABEL = "cache_label"
    private const val KEY_CACHE_CODE = "cache_code"
    private const val KEY_CACHE_TITLE = "cache_title"
    private const val KEY_CACHE_NOTES = "cache_notes"
    private const val KEY_CACHE_PUBLISHED_AT = "cache_published_at"
    private const val KEY_CACHE_DOWNLOAD_URL = "cache_download_url"
    private const val KEY_CACHE_HAS_DIRECT_APK = "cache_has_direct_apk"
    private const val KEY_CACHE_APK_SIZE = "cache_apk_size"
    private const val KEY_CACHE_APK_SHA256 = "cache_apk_sha256"
    private const val KEY_CACHE_ASSET_READY = "cache_asset_ready"
    private const val KEY_CACHE_WORKFLOW_STATUS = "cache_workflow_status"
    private const val KEY_CACHE_CHECKED_AT_MS = "cache_checked_at_ms"
    private const val KEY_CACHE_ETAG = "cache_etag"
    private const val KEY_CACHE_SOURCE = "cache_source"
    private const val KEY_RATE_LIMIT_RESET_UNTIL_MS = "rate_limit_reset_until_ms"
    private const val KEY_RATE_LIMIT_LOGGED_RESET_MS = "rate_limit_logged_reset_ms"
    private const val TIMEOUT_MS = 7000

    fun isAutoCheckEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CHECK, true)

    fun setAutoCheckEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_CHECK, enabled)
            .apply()
    }

    /**
     * Records an in-app update target before launching PackageInstaller so that if the user
     * completes the update and reopens the app at the new version, Home shows "Updated to vX".
     */
    fun recordPendingUpdateTarget(context: Context, versionCode: Int?, versionLabel: String?) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_PENDING_UPDATE_VERSION_CODE, versionCode ?: -1)
            .apply()
    }

    fun recordSuccessfulUpdateLabel(context: Context, versionLabel: String) {
        val clean = versionLabel.trim().removePrefix("v").removePrefix("V")
        if (clean.isBlank()) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_UPDATED_BANNER_VERSION, "v$clean")
            .remove(KEY_PENDING_UPDATE_VERSION_CODE)
            .apply()
    }

    fun clearUpdatedBanner(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_UPDATED_BANNER_VERSION)
            .apply()
    }

    fun detectUpdatedVersionBanner(
        context: Context,
        installedVersionCode: Int = BuildConfig.VERSION_CODE,
        installedVersionName: String = BuildConfig.VERSION_NAME,
    ): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val storedUpdatedBanner = prefs.getString(KEY_UPDATED_BANNER_VERSION, null)
        val lastSeenCode = prefs.getInt(KEY_LAST_SEEN_VERSION_CODE, -1)
        val pendingTargetCode = prefs.getInt(KEY_PENDING_UPDATE_VERSION_CODE, -1)

        var banner: String? = storedUpdatedBanner
        if (lastSeenCode > 0 && installedVersionCode > lastSeenCode) {
            banner = "v${installedVersionName.removePrefix("v").removePrefix("V")}"
            prefs.edit()
                .putString(KEY_UPDATED_BANNER_VERSION, banner)
                .remove(KEY_PENDING_UPDATE_VERSION_CODE)
                .apply()
        } else if (pendingTargetCode > 0 && installedVersionCode >= pendingTargetCode) {
            banner = "v${installedVersionName.removePrefix("v").removePrefix("V")}"
            prefs.edit()
                .putString(KEY_UPDATED_BANNER_VERSION, banner)
                .remove(KEY_PENDING_UPDATE_VERSION_CODE)
                .apply()
        }

        if (lastSeenCode != installedVersionCode) {
            prefs.edit().putInt(KEY_LAST_SEEN_VERSION_CODE, installedVersionCode).apply()
        }
        return banner
    }

    fun loadCachedSnapshot(context: Context): CachedUpdateSnapshot? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val tag = prefs.getString(KEY_CACHE_TAG, null)?.takeIf { it.isNotBlank() } ?: return null
        val checkedAt = prefs.getLong(KEY_CACHE_CHECKED_AT_MS, 0L)
        if (checkedAt <= 0L) return null
        val codeRaw = prefs.getInt(KEY_CACHE_CODE, -1)
        return CachedUpdateSnapshot(
            repoFullName = prefs.getString(KEY_CACHE_REPO, PRIMARY_REPO) ?: PRIMARY_REPO,
            remoteIdentifier = prefs.getString(KEY_CACHE_REMOTE_ID, "$PRIMARY_REPO:$tag") ?: "$PRIMARY_REPO:$tag",
            releaseTag = tag,
            cleanVersionLabel = prefs.getString(KEY_CACHE_LABEL, tag.removePrefix("v").removePrefix("V"))
                ?: tag.removePrefix("v").removePrefix("V"),
            parsedVersionCode = codeRaw.takeIf { it > 0 },
            releaseTitle = prefs.getString(KEY_CACHE_TITLE, null),
            releaseNotes = prefs.getString(KEY_CACHE_NOTES, null),
            publishedAt = prefs.getString(KEY_CACHE_PUBLISHED_AT, null),
            downloadUrl = prefs.getString(KEY_CACHE_DOWNLOAD_URL, RELEASES_URL) ?: RELEASES_URL,
            hasDirectApkAsset = prefs.getBoolean(KEY_CACHE_HAS_DIRECT_APK, false),
            apkSizeBytes = prefs.getLong(KEY_CACHE_APK_SIZE, 0L),
            expectedApkSha256 = prefs.getString(KEY_CACHE_APK_SHA256, null),
            assetReady = prefs.getBoolean(KEY_CACHE_ASSET_READY, false),
            workflowRunStatus = prefs.getString(KEY_CACHE_WORKFLOW_STATUS, null),
            checkedAtMs = checkedAt,
            etag = prefs.getString(KEY_CACHE_ETAG, null),
            sourceLabel = prefs.getString(KEY_CACHE_SOURCE, "cache") ?: "cache",
        )
    }

    fun saveCachedSnapshot(context: Context, outcome: GitHubUpdateOutcome.Success) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CACHE_REPO, outcome.repoFullName)
            .putString(KEY_CACHE_REMOTE_ID, outcome.remoteIdentifier)
            .putString(KEY_CACHE_TAG, outcome.releaseTag)
            .putString(KEY_CACHE_LABEL, outcome.cleanVersionLabel)
            .putInt(KEY_CACHE_CODE, outcome.parsedVersionCode ?: -1)
            .putString(KEY_CACHE_TITLE, outcome.releaseTitle)
            .putString(KEY_CACHE_NOTES, outcome.releaseNotes)
            .putString(KEY_CACHE_PUBLISHED_AT, outcome.publishedAt)
            .putString(KEY_CACHE_DOWNLOAD_URL, outcome.downloadUrl)
            .putBoolean(KEY_CACHE_HAS_DIRECT_APK, outcome.hasDirectApkAsset)
            .putLong(KEY_CACHE_APK_SIZE, outcome.apkSizeBytes)
            .putString(KEY_CACHE_APK_SHA256, outcome.expectedApkSha256)
            .putBoolean(KEY_CACHE_ASSET_READY, outcome.assetReady)
            .putString(KEY_CACHE_WORKFLOW_STATUS, outcome.workflowRunStatus)
            .putLong(KEY_CACHE_CHECKED_AT_MS, outcome.checkedAtMs)
            .putString(KEY_CACHE_ETAG, outcome.etag)
            .putString(KEY_CACHE_SOURCE, outcome.sourceLabel)
            .apply()
    }

    fun getRateLimitResetUntilMs(context: Context): Long =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getLong(KEY_RATE_LIMIT_RESET_UNTIL_MS, 0L)

    fun saveRateLimitResetUntilMs(context: Context, resetUntilMs: Long) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putLong(KEY_RATE_LIMIT_RESET_UNTIL_MS, resetUntilMs)
            .apply()
    }

    fun clearRateLimitState(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_RATE_LIMIT_RESET_UNTIL_MS)
            .remove(KEY_RATE_LIMIT_LOGGED_RESET_MS)
            .apply()
    }

    /**
     * Returns true strictly once per rate-limit reset window so logs never spam warnings.
     */
    fun consumeRateLimitLogOnce(context: Context, resetUntilMs: Long): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val lastLogged = prefs.getLong(KEY_RATE_LIMIT_LOGGED_RESET_MS, 0L)
        if (lastLogged == resetUntilMs) return false
        prefs.edit().putLong(KEY_RATE_LIMIT_LOGGED_RESET_MS, resetUntilMs).apply()
        return true
    }

    fun clearCacheAndCooldownForTesting(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
    }

    fun formatRateLimitRemainingMinutes(resetUntilMs: Long, nowMs: Long = System.currentTimeMillis()): Long {
        val diffMs = (resetUntilMs - nowMs).coerceAtLeast(0L)
        if (diffMs == 0L) return 0L
        return ((diffMs + 59_999L) / 60_000L).coerceAtLeast(1L)
    }

    fun formatRateLimitMessage(resetUntilMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val mins = formatRateLimitRemainingMinutes(resetUntilMs, nowMs).coerceAtLeast(1L)
        return "Too many checks. Will check again in $mins min"
    }

    fun parseRetryAfterSeconds(headerValue: String?): Long? {
        val raw = headerValue?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return raw.toLongOrNull()?.takeIf { it >= 0L }
    }

    fun bodyMentionsRateLimit(text: String?): Boolean {
        if (text.isNullOrBlank()) return false
        val lower = text.lowercase(Locale.US)
        return lower.contains("rate limit") ||
            lower.contains("too many requests") ||
            lower.contains("secondary rate")
    }

    fun detectRateLimit(resp: GitHubHttpResponse, nowMs: Long = System.currentTimeMillis()): RateLimitInfo? {
        val bodyHit = bodyMentionsRateLimit(resp.body) || bodyMentionsRateLimit(resp.errorDetail)
        val isRateLimited = resp.code == 429 ||
            resp.code == 403 && (resp.rateLimitRemaining == 0 || resp.retryAfterSec != null || bodyHit || resp.rateLimitResetEpochSec != null || resp.rateLimitRemaining == null) ||
            resp.rateLimitRemaining == 0 ||
            (resp.code in 200..299 && bodyHit)
        if (!isRateLimited) return null

        val resetUntilMs = when {
            resp.retryAfterSec != null && resp.retryAfterSec > 0L ->
                nowMs + resp.retryAfterSec * 1000L
            resp.rateLimitResetEpochSec != null && resp.rateLimitResetEpochSec * 1000L > nowMs ->
                resp.rateLimitResetEpochSec * 1000L
            else -> nowMs + DEFAULT_RATE_LIMIT_COOLDOWN_MS
        }
        val detail = (resp.errorDetail ?: resp.body ?: "GitHub API rate limit reached (HTTP ${resp.code})")
            .lineSequence()
            .firstOrNull()
            ?.take(160)
            .orEmpty()
        return RateLimitInfo(
            httpStatusCode = resp.code,
            remaining = resp.rateLimitRemaining ?: 0,
            resetUntilMs = resetUntilMs,
            detail = detail,
        )
    }

    suspend fun checkLatestUpdate(
        context: Context,
        installedVersionCode: Int = BuildConfig.VERSION_CODE,
        installedVersionName: String = BuildConfig.VERSION_NAME,
        manual: Boolean = true,
        fetcher: GitHubApiFetcher = defaultFetcher,
    ): GitHubUpdateOutcome = withContext(Dispatchers.IO) {
        val cached = loadCachedSnapshot(context)
        val rateLimitResetUntilMs = getRateLimitResetUntilMs(context)
        val nowMs = System.currentTimeMillis()
        val outcome = checkLatestUpdateSync(
            installedVersionCode = installedVersionCode,
            installedVersionName = installedVersionName,
            manual = manual,
            nowMs = nowMs,
            cachedSnapshot = cached,
            rateLimitResetUntilMs = rateLimitResetUntilMs,
            fetcher = fetcher,
        )
        when (outcome) {
            is GitHubUpdateOutcome.Success -> {
                if (!outcome.fromCache) {
                    saveCachedSnapshot(context, outcome)
                    clearRateLimitState(context)
                }
                outcome
            }
            is GitHubUpdateOutcome.RateLimited -> {
                saveRateLimitResetUntilMs(context, outcome.resetUntilMs)
                val shouldLog = consumeRateLimitLogOnce(context, outcome.resetUntilMs)
                outcome.copy(shouldLogWarning = shouldLog)
            }
            is GitHubUpdateOutcome.Error -> outcome
        }
    }

    internal fun checkLatestUpdateSync(
        installedVersionCode: Int = BuildConfig.VERSION_CODE,
        installedVersionName: String = BuildConfig.VERSION_NAME,
        manual: Boolean = false,
        nowMs: Long = System.currentTimeMillis(),
        cachedSnapshot: CachedUpdateSnapshot? = null,
        rateLimitResetUntilMs: Long = 0L,
        fetcher: GitHubApiFetcher = defaultFetcher,
    ): GitHubUpdateOutcome {
        val cachedSuccess = cachedSnapshot?.toSuccessOutcome(
            installedVersionCode = installedVersionCode,
            installedVersionName = installedVersionName,
            fromCache = true,
        )

        // 1. Respect active rate-limit cooldown: stop ALL checks until reset time.
        if (rateLimitResetUntilMs > nowMs) {
            return GitHubUpdateOutcome.RateLimited(
                message = formatRateLimitMessage(rateLimitResetUntilMs, nowMs),
                resetUntilMs = rateLimitResetUntilMs,
                remainingMinutes = formatRateLimitRemainingMinutes(rateLimitResetUntilMs, nowMs),
                httpStatusCode = 429,
                rateLimitRemaining = 0,
                lastKnownResult = cachedSuccess,
                shouldLogWarning = false,
            )
        }

        // 2. Respect cache intervals (30m for auto-check, 2m even for manual "Check Now").
        if (cachedSnapshot != null) {
            val ageMs = (nowMs - cachedSnapshot.checkedAtMs).coerceAtLeast(0L)
            val minInterval = if (manual) MANUAL_CHECK_MIN_INTERVAL_MS else AUTO_CHECK_CACHE_MS
            if (ageMs < minInterval) {
                return cachedSuccess!!
            }
        }

        // 3. Primary non-API source: update.json on main branch via raw.githubusercontent.com
        val updateJsonOutcome = tryFetchUpdateJson(
            repo = PRIMARY_REPO,
            installedVersionCode = installedVersionCode,
            installedVersionName = installedVersionName,
            nowMs = nowMs,
            fetcher = fetcher,
        )
        if (updateJsonOutcome != null) {
            return updateJsonOutcome
        }

        // 4. Secondary non-API source: github.com/<repo>/releases/latest redirect Location header
        val redirectOutcome = tryFetchLatestRedirect(
            repo = PRIMARY_REPO,
            installedVersionCode = installedVersionCode,
            installedVersionName = installedVersionName,
            nowMs = nowMs,
            cachedSnapshot = cachedSnapshot,
            fetcher = fetcher,
        )
        if (redirectOutcome != null) {
            return redirectOutcome
        }

        // 5. Fallback: GitHub REST API with conditional ETag / If-None-Match & HTTP 304 handling
        val candidates = mutableListOf<RemoteReleaseCandidate>()
        var offlineDetected = false
        var detectedRateLimit: RateLimitInfo? = null
        var lastHttpStatus: Int? = null
        var lastErrorMsg: String? = null
        var latestEtag: String? = cachedSnapshot?.etag

        for (repo in TRACKED_REPOS) {
            val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
            val resp = try {
                fetcher.getWithHeaders(
                    url = apiUrl,
                    ifNoneMatch = cachedSnapshot?.etag,
                    headOnly = false,
                )
            } catch (e: Exception) {
                if (isNetworkException(e)) {
                    offlineDetected = true
                }
                lastErrorMsg = e.message ?: e::class.java.simpleName
                continue
            }

            if (resp.isOfflineOrNetworkError) {
                offlineDetected = true
                lastErrorMsg = resp.errorDetail ?: "No internet connection"
                continue
            }

            // HTTP 304 Not Modified: reuse cached result without failing!
            if (resp.code == 304 && cachedSnapshot != null) {
                return cachedSnapshot.toSuccessOutcome(
                    installedVersionCode = installedVersionCode,
                    installedVersionName = installedVersionName,
                    fromCache = false,
                    sourceOverride = "github_api_304",
                ).copy(
                    checkedAtMs = nowMs,
                    etag = resp.etag ?: cachedSnapshot.etag,
                )
            }

            // Rate-limit check (403, 429, remaining=0, OR HTTP 200 containing "rate limit")
            val rl = detectRateLimit(resp, nowMs)
            if (rl != null) {
                detectedRateLimit = rl
                lastHttpStatus = rl.httpStatusCode
                lastErrorMsg = rl.detail
                continue
            }

            if (resp.code == 404) {
                continue
            }

            if (resp.code !in 200..299 || resp.body.isNullOrBlank()) {
                lastHttpStatus = resp.code
                lastErrorMsg = "HTTP ${resp.code} from $repo: ${resp.errorDetail ?: "unexpected response"}"
                continue
            }

            if (!resp.etag.isNullOrBlank()) {
                latestEtag = resp.etag
            }

            val parsed = parseReleaseJson(repo, resp.body) ?: continue
            // If release has a .sha256 sidecar asset and no embedded SHA-256 yet, try reading it cleanly
            val resolvedCandidate = if (parsed.expectedApkSha256 == null && !parsed.sha256AssetUrl.isNullOrBlank()) {
                val sidecarResp = runCatching { fetcher.get(parsed.sha256AssetUrl) }.getOrNull()
                val sidecarSha = if (sidecarResp != null && sidecarResp.code in 200..299) {
                    val firstToken = sidecarResp.body?.trim()?.split(Regex("\\s+"))?.firstOrNull()
                    ApkInstallVerifier.normalizeSha256Hex(firstToken)
                } else {
                    null
                }
                if (sidecarSha != null) parsed.copy(expectedApkSha256 = sidecarSha) else parsed
            } else {
                parsed
            }
            candidates += resolvedCandidate
        }

        if (candidates.isEmpty()) {
            if (detectedRateLimit != null) {
                return GitHubUpdateOutcome.RateLimited(
                    message = formatRateLimitMessage(detectedRateLimit.resetUntilMs, nowMs),
                    resetUntilMs = detectedRateLimit.resetUntilMs,
                    remainingMinutes = formatRateLimitRemainingMinutes(detectedRateLimit.resetUntilMs, nowMs),
                    httpStatusCode = detectedRateLimit.httpStatusCode,
                    rateLimitRemaining = detectedRateLimit.remaining,
                    lastKnownResult = cachedSuccess,
                    shouldLogWarning = true,
                )
            }
            if (offlineDetected) {
                return GitHubUpdateOutcome.Error(
                    message = "No internet connection while checking GitHub Releases.",
                    errorKind = UpdateErrorKind.OFFLINE,
                )
            }
            if (lastHttpStatus != null && lastErrorMsg != null) {
                return GitHubUpdateOutcome.Error(
                    message = lastErrorMsg,
                    errorKind = UpdateErrorKind.HTTP_ERROR,
                    httpStatusCode = lastHttpStatus,
                )
            }
            return GitHubUpdateOutcome.Error(
                message = "No published GitHub Releases found in $PRIMARY_REPO.",
                errorKind = UpdateErrorKind.NO_RELEASES,
            )
        }

        val newest = candidates.maxWith { a, b ->
            UpdateVersionComparator.compareCandidates(a, b)
        }
        val updateAvailable = UpdateVersionComparator.isNewerThanInstalled(
            candidate = newest,
            installedVersionCode = installedVersionCode,
            installedVersionName = installedVersionName,
        )

        val remoteId = "${newest.repoFullName}:${newest.tagName}"
        val workflowRunStatus = if (updateAvailable && !newest.assetReady) {
            fetchLatestWorkflowRunStatus(newest.repoFullName, fetcher)
        } else {
            null
        }
        return GitHubUpdateOutcome.Success(
            repoFullName = newest.repoFullName,
            remoteIdentifier = remoteId,
            releaseTag = newest.tagName,
            cleanVersionLabel = newest.cleanVersionLabel,
            parsedVersionCode = newest.parsedVersionCode,
            releaseTitle = newest.releaseName ?: newest.tagName,
            releaseNotes = newest.releaseNotes,
            publishedAt = newest.publishedAt,
            downloadUrl = newest.apkDownloadUrl ?: newest.htmlUrl ?: RELEASES_URL,
            hasDirectApkAsset = !newest.apkDownloadUrl.isNullOrBlank(),
            apkSizeBytes = newest.apkSizeBytes,
            expectedApkSha256 = newest.expectedApkSha256,
            updateAvailable = updateAvailable,
            checkedRepos = TRACKED_REPOS,
            assetReady = newest.assetReady,
            workflowRunStatus = workflowRunStatus,
            fromCache = false,
            checkedAtMs = nowMs,
            etag = latestEtag,
            sourceLabel = "github_api",
        )
    }

    private fun tryFetchUpdateJson(
        repo: String,
        installedVersionCode: Int,
        installedVersionName: String,
        nowMs: Long,
        fetcher: GitHubApiFetcher,
    ): GitHubUpdateOutcome.Success? {
        val resp = runCatching { fetcher.getWithHeaders(UPDATE_JSON_URL, ifNoneMatch = null, headOnly = false) }
            .getOrNull() ?: return null
        if (resp.code !in 200..299 || resp.body.isNullOrBlank()) return null
        if (bodyMentionsRateLimit(resp.body)) return null
        val candidate = parseUpdateJson(repo, resp.body) ?: return null
        val updateAvailable = UpdateVersionComparator.isNewerThanInstalled(
            candidate = candidate,
            installedVersionCode = installedVersionCode,
            installedVersionName = installedVersionName,
        )
        return GitHubUpdateOutcome.Success(
            repoFullName = candidate.repoFullName,
            remoteIdentifier = "${candidate.repoFullName}:${candidate.tagName}",
            releaseTag = candidate.tagName,
            cleanVersionLabel = candidate.cleanVersionLabel,
            parsedVersionCode = candidate.parsedVersionCode,
            releaseTitle = candidate.releaseName ?: candidate.tagName,
            releaseNotes = candidate.releaseNotes,
            publishedAt = candidate.publishedAt,
            downloadUrl = candidate.apkDownloadUrl ?: candidate.htmlUrl ?: RELEASES_URL,
            hasDirectApkAsset = !candidate.apkDownloadUrl.isNullOrBlank(),
            apkSizeBytes = candidate.apkSizeBytes,
            expectedApkSha256 = candidate.expectedApkSha256,
            updateAvailable = updateAvailable,
            checkedRepos = TRACKED_REPOS,
            assetReady = candidate.assetReady,
            fromCache = false,
            checkedAtMs = nowMs,
            etag = resp.etag,
            sourceLabel = "update_json",
        )
    }

    private fun tryFetchLatestRedirect(
        repo: String,
        installedVersionCode: Int,
        installedVersionName: String,
        nowMs: Long,
        cachedSnapshot: CachedUpdateSnapshot?,
        fetcher: GitHubApiFetcher,
    ): GitHubUpdateOutcome.Success? {
        val resp = runCatching {
            fetcher.getWithHeaders(LATEST_RELEASE_REDIRECT_URL, ifNoneMatch = null, headOnly = true)
        }.getOrNull() ?: return null
        if (resp.code !in 300..399) return null
        val tag = extractTagFromRedirectLocation(resp.locationHeader) ?: return null
        // Reuse cached metadata if it matches the exact redirected tag
        if (cachedSnapshot != null && cachedSnapshot.releaseTag.equals(tag, ignoreCase = true)) {
            return cachedSnapshot.toSuccessOutcome(
                installedVersionCode = installedVersionCode,
                installedVersionName = installedVersionName,
                fromCache = false,
                sourceOverride = "release_redirect",
            ).copy(checkedAtMs = nowMs)
        }
        val cleanVersion = tag.trim().removePrefix("v").removePrefix("V")
        val apkUrl = "https://github.com/$repo/releases/download/$tag/USB-Switcher-$tag.apk"
        val candidate = RemoteReleaseCandidate(
            repoFullName = repo,
            tagName = tag,
            releaseName = "USB Switcher $tag",
            releaseNotes = null,
            publishedAt = null,
            parsedVersionCode = null,
            semverParts = UpdateVersionComparator.parseSemverParts(tag),
            apkDownloadUrl = apkUrl,
            htmlUrl = "https://github.com/$repo/releases/tag/$tag",
            apkAssetName = "USB-Switcher-$tag.apk",
            apkSizeBytes = 0L,
            assetReady = false,
        )
        val updateAvailable = UpdateVersionComparator.isNewerThanInstalled(
            candidate = candidate,
            installedVersionCode = installedVersionCode,
            installedVersionName = installedVersionName,
        )
        return GitHubUpdateOutcome.Success(
            repoFullName = repo,
            remoteIdentifier = "$repo:$tag",
            releaseTag = tag,
            cleanVersionLabel = cleanVersion,
            parsedVersionCode = null,
            releaseTitle = candidate.releaseName,
            releaseNotes = null,
            publishedAt = null,
            downloadUrl = apkUrl,
            hasDirectApkAsset = true,
            apkSizeBytes = 0L,
            expectedApkSha256 = null,
            updateAvailable = updateAvailable,
            checkedRepos = TRACKED_REPOS,
            assetReady = false,
            fromCache = false,
            checkedAtMs = nowMs,
            sourceLabel = "release_redirect",
        )
    }

    internal fun extractTagFromRedirectLocation(locationHeader: String?): String? {
        val loc = locationHeader?.trim().orEmpty()
        if (loc.isEmpty()) return null
        val marker = "/releases/tag/"
        val idx = loc.indexOf(marker)
        if (idx < 0) return null
        val tag = loc.substring(idx + marker.length)
            .substringBefore('?')
            .substringBefore('#')
            .trim('/')
        return tag.takeIf { it.isNotBlank() && !it.contains('/') }
    }

    internal fun parseUpdateJson(repoFullName: String, rawJson: String): RemoteReleaseCandidate? {
        return runCatching {
            val json = JSONObject(rawJson)
            val versionName = json.optString("versionName").trim()
                .ifBlank { json.optString("version").trim() }
            val releaseTag = json.optString("releaseTag").trim()
                .ifBlank { if (versionName.isNotBlank()) "v${versionName.removePrefix("v").removePrefix("V")}" else "" }
            if (releaseTag.isBlank()) return@runCatching null

            val cleanName = versionName.ifBlank { releaseTag.removePrefix("v").removePrefix("V") }
            val versionCode = json.optInt("versionCode", -1).takeIf { it > 0 }
            val apkUrl = json.optString("apkUrl").trim()
                .ifBlank { json.optString("downloadUrl").trim() }
                .takeIf { it.startsWith("https://") }
            val size = json.optLong("size", 0L).let { if (it > 0L) it else json.optLong("apkSizeBytes", 0L) }
            val rawSha = json.optString("sha256").trim()
                .ifBlank { json.optString("apkSha256").trim() }
                .takeIf { it.isNotBlank() }
            val sha256 = ApkInstallVerifier.normalizeSha256Hex(rawSha)
            val publishedAt = json.optString("publishedAt").trim().takeIf { it.isNotBlank() }
            val notes = json.optString("releaseNotes").trim().takeIf { it.isNotBlank() }
            val assetReady = !apkUrl.isNullOrBlank() && size > 0L

            RemoteReleaseCandidate(
                repoFullName = repoFullName,
                tagName = releaseTag,
                releaseName = "USB Switcher v$cleanName",
                releaseNotes = notes,
                publishedAt = publishedAt,
                parsedVersionCode = versionCode,
                semverParts = UpdateVersionComparator.parseSemverParts(cleanName),
                apkDownloadUrl = apkUrl,
                htmlUrl = "https://github.com/$repoFullName/releases/tag/$releaseTag",
                apkAssetName = apkUrl?.substringAfterLast('/'),
                apkSizeBytes = size.coerceAtLeast(0L),
                expectedApkSha256 = sha256,
                assetState = if (assetReady) "uploaded" else null,
                assetReady = assetReady,
            )
        }.getOrNull()
    }

    internal fun fetchLatestWorkflowRunStatus(repoFullName: String, fetcher: GitHubApiFetcher): String? {
        val url = "https://api.github.com/repos/$repoFullName/actions/runs?per_page=1"
        val resp = runCatching { fetcher.get(url) }.getOrNull() ?: return null
        if (resp.code !in 200..299 || resp.body.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(resp.body)
            val runs = root.optJSONArray("workflow_runs") ?: return@runCatching null
            if (runs.length() == 0) return@runCatching null
            val first = runs.optJSONObject(0) ?: return@runCatching null
            val status = first.optString("status").trim()
            val conclusion = first.optString("conclusion").trim()
            when {
                status.equals("completed", ignoreCase = true) && conclusion.isNotBlank() -> conclusion.lowercase(Locale.US)
                status.isNotBlank() -> status.lowercase(Locale.US)
                else -> null
            }
        }.getOrNull()
    }

    internal fun parseReleaseJson(repoFullName: String, rawJson: String): RemoteReleaseCandidate? {
        return runCatching {
            val json = JSONObject(rawJson)
            if (json.optBoolean("draft", false)) return@runCatching null
            val tagName = json.optString("tag_name").trim().takeIf { it.isNotBlank() } ?: return@runCatching null
            val releaseName = json.optString("name").trim().takeIf { it.isNotBlank() }
            val body = json.optString("body").trim().takeIf { it.isNotBlank() }
            val publishedAt = json.optString("published_at").trim().takeIf { it.isNotBlank() }
            val htmlUrl = json.optString("html_url").trim().takeIf { it.isNotBlank() }

            var apkUrl: String? = null
            var apkName: String? = null
            var apkSize = 0L
            var assetDigest: String? = null
            var assetState: String? = null
            var sha256AssetUrl: String? = null

            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name").trim()
                    if (apkUrl == null && name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url").trim().takeIf { it.isNotBlank() }
                        apkName = name
                        apkSize = asset.optLong("size", 0L)
                        assetDigest = asset.optString("digest").trim().takeIf { it.isNotBlank() }
                        assetState = asset.optString("state").trim().takeIf { it.isNotBlank() }
                    } else if (sha256AssetUrl == null && name.endsWith(".sha256", ignoreCase = true)) {
                        sha256AssetUrl = asset.optString("browser_download_url").trim().takeIf { it.isNotBlank() }
                    }
                }
            }

            val assetReady = !apkUrl.isNullOrBlank() &&
                apkSize > 0L &&
                (assetState.isNullOrBlank() || assetState.equals("uploaded", ignoreCase = true))

            RemoteReleaseCandidate(
                repoFullName = repoFullName,
                tagName = tagName,
                releaseName = releaseName,
                releaseNotes = body?.lineSequence()?.take(4)?.joinToString("\n"),
                publishedAt = publishedAt,
                parsedVersionCode = UpdateVersionComparator.extractVersionCode(tagName, releaseName, body),
                semverParts = UpdateVersionComparator.parseSemverParts(tagName),
                apkDownloadUrl = apkUrl,
                htmlUrl = htmlUrl,
                apkAssetName = apkName,
                apkSizeBytes = apkSize,
                expectedApkSha256 = UpdateVersionComparator.extractPublishedApkSha256(body, assetDigest),
                sha256AssetUrl = sha256AssetUrl,
                assetState = assetState,
                assetReady = assetReady,
            )
        }.getOrNull()
    }

    private val defaultFetcher: GitHubApiFetcher = object : GitHubApiFetcher {
        override fun get(url: String): GitHubHttpResponse = getWithHeaders(url, null, false)

        override fun getWithHeaders(
            url: String,
            ifNoneMatch: String?,
            headOnly: Boolean,
        ): GitHubHttpResponse {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = if (headOnly) "HEAD" else "GET"
                instanceFollowRedirects = !headOnly
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                when {
                    url.contains("api.github.com") -> setRequestProperty("Accept", "application/vnd.github+json")
                    url.endsWith(".json") -> setRequestProperty("Accept", "application/json")
                    else -> setRequestProperty("Accept", "*/*")
                }
                setRequestProperty("User-Agent", "USBSwitcher-Android/${BuildConfig.VERSION_NAME}")
                if (!ifNoneMatch.isNullOrBlank()) {
                    setRequestProperty("If-None-Match", ifNoneMatch)
                }
            }
            return try {
                val code = conn.responseCode
                val remaining = conn.getHeaderField("X-RateLimit-Remaining")?.toIntOrNull()
                val resetEpoch = conn.getHeaderField("X-RateLimit-Reset")?.toLongOrNull()
                val retryAfter = parseRetryAfterSeconds(conn.getHeaderField("Retry-After"))
                val etag = conn.getHeaderField("ETag")
                val location = conn.getHeaderField("Location")
                val body = if (headOnly || code == 304) {
                    null
                } else {
                    val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                    stream?.bufferedReader()?.use { it.readText() }
                }
                GitHubHttpResponse(
                    code = code,
                    body = if (code in 200..299) body else null,
                    rateLimitRemaining = remaining,
                    rateLimitResetEpochSec = resetEpoch,
                    errorDetail = if (code !in 200..299) body?.take(200) else null,
                    etag = etag,
                    retryAfterSec = retryAfter,
                    locationHeader = location,
                )
            } catch (e: Exception) {
                GitHubHttpResponse(
                    code = -1,
                    errorDetail = e.message ?: e::class.java.simpleName,
                    isOfflineOrNetworkError = isNetworkException(e),
                )
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun isNetworkException(e: Throwable): Boolean =
        e is UnknownHostException ||
            e is ConnectException ||
            e is NoRouteToHostException ||
            e is SocketTimeoutException ||
            e is IOException
}

object ApkUpdateInstaller {

    const val UPDATE_CACHE_DIR_NAME = "apk_updates"

    fun updateCacheDir(context: Context): File = File(context.cacheDir, UPDATE_CACHE_DIR_NAME)

    private fun apkCacheDirs(context: Context): List<File> = buildList {
        add(updateCacheDir(context))
        add(File(context.filesDir, UPDATE_CACHE_DIR_NAME))
        context.externalCacheDir?.let { add(File(it, UPDATE_CACHE_DIR_NAME)) }
    }

    private fun rootStaleApkFiles(context: Context): List<File> = buildList {
        listOfNotNull(context.cacheDir, context.filesDir, context.externalCacheDir).forEach { root ->
            if (root.exists() && root.isDirectory) {
                root.listFiles()?.forEach { f ->
                    if (f.isFile && f.name.endsWith(".apk", ignoreCase = true)) {
                        add(f)
                    }
                }
            }
        }
    }

    fun getUpdateCacheSizeBytes(context: Context): Long {
        var total = 0L
        apkCacheDirs(context).forEach { dir ->
            if (dir.exists() && dir.isDirectory) {
                total += dir.walkTopDown()
                    .filter { it.isFile }
                    .sumOf { it.length().coerceAtLeast(0L) }
            }
        }
        rootStaleApkFiles(context).forEach { file ->
            total += file.length().coerceAtLeast(0L)
        }
        return total
    }

    /**
     * Deletes any cached update APK files in cacheDir/apk_updates, filesDir/apk_updates,
     * externalCacheDir/apk_updates, and stale *.apk files in those root dirs.
     */
    fun cleanupUpdateCacheWithReport(context: Context): CacheCleanupReport {
        val deletedNames = mutableListOf<String>()
        var freed = 0L
        apkCacheDirs(context).forEach { dir ->
            if (dir.exists() && dir.isDirectory) {
                dir.listFiles()?.forEach { child ->
                    freed += deleteRecursivelyAndCount(child, deletedNames)
                }
            }
        }
        rootStaleApkFiles(context).forEach { file ->
            val len = file.length().coerceAtLeast(0L)
            if (runCatching { file.delete() }.getOrDefault(false)) {
                freed += len
                deletedNames += file.name
            }
        }
        return CacheCleanupReport(deletedFiles = deletedNames, bytesFreed = freed)
    }

    fun cleanupUpdateCache(context: Context): Long =
        cleanupUpdateCacheWithReport(context).bytesFreed

    private fun deleteRecursivelyAndCount(target: File, deletedNames: MutableList<String>): Long {
        var bytes = 0L
        if (target.isDirectory) {
            target.listFiles()?.forEach { child ->
                bytes += deleteRecursivelyAndCount(child, deletedNames)
            }
            runCatching { target.delete() }
        } else if (target.isFile) {
            val len = target.length().coerceAtLeast(0L)
            if (runCatching { target.delete() }.getOrDefault(false)) {
                bytes += len
                deletedNames += target.name
            }
        }
        return bytes
    }

    fun formatCacheSizeBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe == 0L -> "0 B"
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            else -> String.format(Locale.US, "%.2f MB", safe / (1024.0 * 1024.0))
        }
    }

    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        versionLabel: String,
        expectedSizeBytes: Long = 0L,
        expectedSha256: String? = null,
        onProgressPercent: (Int) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        val dir = updateCacheDir(context).apply { mkdirs() }
        dir.listFiles()?.forEach { old ->
            if (old.isFile && old.name.endsWith(".apk", ignoreCase = true)) {
                old.delete()
            }
        }
        val safeTag = versionLabel.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "latest" }
        val outFile = File(dir, "USB-Switcher-$safeTag.apk")

        runCatching {
            val conn = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                instanceFollowRedirects = true
                connectTimeout = 10_000
                readTimeout = 25_000
                setRequestProperty("User-Agent", "USBSwitcher-Android/${BuildConfig.VERSION_NAME}")
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    error("APK download failed with HTTP $code")
                }
                val contentType = conn.contentType.orEmpty().lowercase(Locale.US)
                if (contentType.contains("text/html")) {
                    error("${ApkInstallVerifier.INCOMPLETE_DOWNLOAD_MESSAGE} (server returned HTML instead of APK)")
                }
                val totalBytes = if (conn.contentLengthLong > 0L) conn.contentLengthLong else expectedSizeBytes
                var downloaded = 0L
                val buf = ByteArray(16 * 1024)
                conn.inputStream.use { input ->
                    FileOutputStream(outFile).use { output ->
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            downloaded += read
                            if (totalBytes > 0L) {
                                val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                onProgressPercent(pct)
                            }
                        }
                        output.flush()
                    }
                }
                val actualLen = outFile.length()
                if (!outFile.exists() || actualLen < 10_000L) {
                    error("${ApkInstallVerifier.INCOMPLETE_DOWNLOAD_MESSAGE} (got $actualLen B)")
                }
                if (expectedSizeBytes > 0L && actualLen != expectedSizeBytes) {
                    error("${ApkInstallVerifier.INCOMPLETE_DOWNLOAD_MESSAGE} (got $actualLen B, expected $expectedSizeBytes B)")
                }
                val zipCheck = ApkInstallVerifier.isValidZipApk(outFile)
                if (!zipCheck.valid) {
                    error(zipCheck.reason)
                }
                val normExpectedSha = ApkInstallVerifier.normalizeSha256Hex(expectedSha256)
                if (normExpectedSha != null) {
                    val actualSha = ApkInstallVerifier.computeFileSha256Hex(outFile)
                    if (actualSha == null || actualSha != normExpectedSha) {
                        error("${ApkInstallVerifier.INCOMPLETE_DOWNLOAD_MESSAGE} (SHA-256 mismatch)")
                    }
                }
                onProgressPercent(100)
                outFile
            } finally {
                conn.disconnect()
            }
        }.onFailure {
            runCatching { if (outFile.exists()) outFile.delete() }
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(true)
        } else {
            true
        }
    }

    suspend fun installViaPackageInstallerSession(
        context: Context,
        apkFile: File,
    ): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val packageInstaller = context.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(
                PackageInstaller.SessionParams.MODE_FULL_INSTALL,
            ).apply {
                setAppPackageName(context.packageName)
                setSize(apkFile.length())
            }
            val sessionId = packageInstaller.createSession(params)
            val session = packageInstaller.openSession(sessionId)
            try {
                FileInputStream(apkFile).use { input ->
                    session.openWrite("base.apk", 0L, apkFile.length()).use { out ->
                        input.copyTo(out, bufferSize = 32 * 1024)
                        session.fsync(out)
                    }
                }

                val callbackIntent = Intent(context, ApkInstallStatusReceiver::class.java).apply {
                    action = ApkInstallStatusReceiver.ACTION_INSTALL_STATUS
                }
                val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                } else {
                    PendingIntent.FLAG_UPDATE_CURRENT
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    context,
                    sessionId,
                    callbackIntent,
                    flags,
                )
                session.commit(pendingIntent.intentSender)
                sessionId
            } catch (t: Throwable) {
                runCatching { session.abandon() }
                throw t
            } finally {
                runCatching { session.close() }
            }
        }
    }

    const val SYSTEM_INSTALLER_FALLBACK_MESSAGE =
        "Android blocked the in-app install. Opening the system installer. On Xiaomi/MIUI also check Settings > Apps > USB Switcher > Other permissions (install apps)."

    fun shouldLaunchSystemInstallerFallback(
        status: Int,
        statusMessage: String?,
        hasVerifiedApkFile: Boolean,
    ): Boolean {
        if (!hasVerifiedApkFile) return false
        if (status == PackageInstaller.STATUS_SUCCESS || status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            return false
        }
        val lower = statusMessage.orEmpty().lowercase(Locale.US)
        if (lower.contains("internal_error") ||
            lower.contains("permission denied") ||
            lower.contains("miui") ||
            lower.contains("hyperos") ||
            lower.contains("blocked")
        ) {
            return true
        }
        return when (status) {
            PackageInstaller.STATUS_FAILURE,
            PackageInstaller.STATUS_FAILURE_BLOCKED -> true
            PackageInstaller.STATUS_FAILURE_ABORTED,
            PackageInstaller.STATUS_FAILURE_CONFLICT,
            PackageInstaller.STATUS_FAILURE_INVALID,
            PackageInstaller.STATUS_FAILURE_STORAGE,
            PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> false
            else -> true
        }
    }

    fun buildSystemInstallerIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun launchSystemInstaller(context: Context, apkFile: File): Result<Unit> = runCatching {
        val intent = buildSystemInstallerIntent(context, apkFile)
        context.startActivity(intent)
    }

    fun buildUnknownAppSourcesSettingsIntent(context: Context): Intent {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}"),
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
    }
}

sealed interface GitHubUpdateOutcome {
    data class Success(
        val repoFullName: String,
        val remoteIdentifier: String,
        val releaseTag: String,
        val cleanVersionLabel: String,
        val parsedVersionCode: Int?,
        val releaseTitle: String?,
        val releaseNotes: String?,
        val publishedAt: String?,
        val downloadUrl: String,
        val hasDirectApkAsset: Boolean,
        val apkSizeBytes: Long,
        val expectedApkSha256: String?,
        val updateAvailable: Boolean,
        val checkedRepos: List<String>,
        val assetReady: Boolean = hasDirectApkAsset && apkSizeBytes > 0L,
        val workflowRunStatus: String? = null,
        val fromCache: Boolean = false,
        val checkedAtMs: Long = 0L,
        val etag: String? = null,
        val sourceLabel: String = "github_api",
    ) : GitHubUpdateOutcome

    data class RateLimited(
        val message: String,
        val resetUntilMs: Long,
        val remainingMinutes: Long,
        val httpStatusCode: Int? = null,
        val rateLimitRemaining: Int? = 0,
        val lastKnownResult: Success? = null,
        val shouldLogWarning: Boolean = true,
    ) : GitHubUpdateOutcome

    data class Error(
        val message: String,
        val errorKind: UpdateErrorKind = UpdateErrorKind.HTTP_ERROR,
        val httpStatusCode: Int? = null,
        val rateLimitRemaining: Int? = null,
    ) : GitHubUpdateOutcome
}

data class UpdateUiState(
    val autoCheckEnabled: Boolean = true,
    val isChecking: Boolean = false,
    val isDownloadingApk: Boolean = false,
    val isInstallingApk: Boolean = false,
    val downloadProgressPercent: Int = 0,
    val downloadedApkPath: String? = null,
    val needsUnknownSourcesPermission: Boolean = false,
    val updateAvailable: Boolean = false,
    val updatedToVersionLabel: String? = null,
    val sourceRepo: String? = null,
    val remoteIdentifier: String? = null,
    val releaseTag: String? = null,
    val cleanVersionLabel: String? = null,
    val parsedVersionCode: Int? = null,
    val commitShaShort: String? = null,
    val commitMessage: String? = null,
    val publishedAt: String? = null,
    val downloadUrl: String = GitHubRepoConfig.RELEASES_URL,
    val hasDirectApkAsset: Boolean = false,
    val apkSizeBytes: Long = 0L,
    val expectedApkSha256: String? = null,
    val errorKind: UpdateErrorKind = UpdateErrorKind.NONE,
    val lastHttpStatusCode: Int? = null,
    val rateLimitRemaining: Int? = null,
    val isRateLimited: Boolean = false,
    val rateLimitResetUntilMs: Long = 0L,
    val rateLimitRemainingMin: Long = 0L,
    val updateSourceLabel: String? = null,
    val lastCheckedAtMs: Long = 0L,
    val statusMessage: String? = null,
    val lastErrorWasManual: Boolean = false,
    val isNoticeDismissed: Boolean = false,
    val showUpdateDialog: Boolean = false,
    val preInstallVerification: PreInstallVerificationResult? = null,
    val lastInstallerStatusCode: Int? = null,
    val lastInstallerStatusMessage: String? = null,
    val installFailureReport: FailureDiagnosticsReport? = null,
    val updateCacheSizeBytes: Long = 0L,
    val assetReady: Boolean = true,
    val isUpdateComingSoon: Boolean = false,
    val comingSoonRetryCount: Int = 0,
    val comingSoonUntilMs: Long = 0L,
    val comingSoonRemainingSec: Long = 0L,
    val workflowRunStatus: String? = null,
    val certWarningMessage: String? = null,
    val systemInstallerFallbackMessage: String? = null,
)
