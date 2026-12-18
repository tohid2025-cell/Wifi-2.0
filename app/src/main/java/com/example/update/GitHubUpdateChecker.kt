package com.example.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.BuildConfig
import java.io.File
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
}

data class GitHubHttpResponse(
    val code: Int,
    val body: String? = null,
    val rateLimitRemaining: Int? = null,
    val rateLimitResetEpochSec: Long? = null,
    val errorDetail: String? = null,
    val isOfflineOrNetworkError: Boolean = false,
)

fun interface GitHubApiFetcher {
    fun get(url: String): GitHubHttpResponse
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
) {
    val cleanVersionLabel: String
        get() = tagName.trim().removePrefix("v").removePrefix("V")
}

object UpdateVersionComparator {

    private val VERSION_CODE_REGEX = Regex(
        """(?:versionCode|build(?:\s*number)?|code)\s*[:=#]?\s*(\d+)""",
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
     * Compares two candidates from any tracked GitHub repositories.
     * Returns > 0 when [a] is newer than [b], < 0 when older, 0 when equal.
     */
    fun compareCandidates(a: RemoteReleaseCandidate, b: RemoteReleaseCandidate): Int {
        // 1) Prefer numeric semver comparison when both have semver tags
        val semCmp = compareSemverLists(a.semverParts, b.semverParts)
        if (semCmp != 0) return semCmp

        // 2) Compare explicit versionCode if both present
        if (a.parsedVersionCode != null && b.parsedVersionCode != null) {
            val codeCmp = a.parsedVersionCode.compareTo(b.parsedVersionCode)
            if (codeCmp != 0) return codeCmp
        } else if (a.parsedVersionCode != null) {
            return 1
        } else if (b.parsedVersionCode != null) {
            return -1
        }

        // 3) ISO-8601 publishedAt timestamp string comparison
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
    const val REPO = "Wifi-2.0"
    const val PRIMARY_REPO = "tohid2025-cell/Wifi-"
    const val SECONDARY_REPO = "tohid2025-cell/Wifi-2.0"
    val TRACKED_REPOS = listOf(PRIMARY_REPO, SECONDARY_REPO)

    const val REPO_URL = "https://github.com/$OWNER/$REPO"
    const val RELEASES_URL = "https://github.com/$OWNER/$REPO/releases"
    private const val PREFS_NAME = "usb_switcher_update_prefs"
    private const val KEY_AUTO_CHECK = "auto_check_updates"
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

    suspend fun checkLatestUpdate(
        context: Context,
        installedVersionCode: Int = BuildConfig.VERSION_CODE,
        installedVersionName: String = BuildConfig.VERSION_NAME,
        fetcher: GitHubApiFetcher = defaultFetcher,
    ): GitHubUpdateOutcome = withContext(Dispatchers.IO) {
        checkLatestUpdateSync(
            installedVersionCode = installedVersionCode,
            installedVersionName = installedVersionName,
            fetcher = fetcher,
        )
    }

    internal fun checkLatestUpdateSync(
        installedVersionCode: Int = BuildConfig.VERSION_CODE,
        installedVersionName: String = BuildConfig.VERSION_NAME,
        fetcher: GitHubApiFetcher = defaultFetcher,
    ): GitHubUpdateOutcome {
        val candidates = mutableListOf<RemoteReleaseCandidate>()
        var offlineDetected = false
        var rateLimitedRemaining: Int? = null
        var rateLimitedResetSec: Long? = null
        var rateLimitedHttpCode: Int? = null
        var lastHttpStatus: Int? = null
        var lastErrorMsg: String? = null

        for (repo in TRACKED_REPOS) {
            val apiUrl = "https://api.github.com/repos/$repo/releases/latest"
            val resp = try {
                fetcher.get(apiUrl)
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

            if (resp.code == 403 || resp.code == 429 || resp.rateLimitRemaining == 0) {
                rateLimitedHttpCode = resp.code
                rateLimitedRemaining = resp.rateLimitRemaining ?: 0
                rateLimitedResetSec = resp.rateLimitResetEpochSec
                lastHttpStatus = resp.code
                lastErrorMsg = "GitHub API rate limit exceeded (HTTP ${resp.code})"
                continue
            }

            if (resp.code == 404) {
                // Repo may not have a published GitHub Release yet; skip cleanly
                continue
            }

            if (resp.code !in 200..299 || resp.body.isNullOrBlank()) {
                lastHttpStatus = resp.code
                lastErrorMsg = "HTTP ${resp.code} from $repo: ${resp.errorDetail ?: "unexpected response"}"
                continue
            }

            parseReleaseJson(repo, resp.body)?.let { candidates += it }
        }

        if (candidates.isEmpty()) {
            if (rateLimitedHttpCode != null) {
                val resetNote = rateLimitedResetSec?.let { epoch ->
                    val waitMin = (((epoch * 1000L) - System.currentTimeMillis()).coerceAtLeast(0L) / 60_000L) + 1L
                    " (resets in ~${waitMin}m)"
                }.orEmpty()
                return GitHubUpdateOutcome.Error(
                    message = "GitHub API rate limit reached (HTTP $rateLimitedHttpCode)$resetNote.",
                    errorKind = UpdateErrorKind.RATE_LIMITED,
                    httpStatusCode = rateLimitedHttpCode,
                    rateLimitRemaining = rateLimitedRemaining,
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
                message = "No published GitHub Releases found in ${TRACKED_REPOS.joinToString(" or ")}.",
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
        return GitHubUpdateOutcome.Success(
            repoFullName = newest.repoFullName,
            remoteIdentifier = remoteId,
            releaseTag = newest.tagName,
            cleanVersionLabel = newest.cleanVersionLabel,
            parsedVersionCode = newest.parsedVersionCode,
            releaseTitle = newest.releaseName ?: newest.tagName,
            releaseNotes = newest.releaseNotes,
            publishedAt = newest.publishedAt,
            downloadUrl = newest.apkDownloadUrl ?: newest.htmlUrl ?: "https://github.com/${newest.repoFullName}/releases",
            hasDirectApkAsset = !newest.apkDownloadUrl.isNullOrBlank(),
            apkSizeBytes = newest.apkSizeBytes,
            updateAvailable = updateAvailable,
            checkedRepos = TRACKED_REPOS,
        )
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
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name").trim()
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url").trim().takeIf { it.isNotBlank() }
                        apkName = name
                        apkSize = asset.optLong("size", 0L)
                        break
                    }
                }
            }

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
            )
        }.getOrNull()
    }

    private val defaultFetcher = GitHubApiFetcher { urlString ->
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "USBSwitcher-Android/${BuildConfig.VERSION_NAME}")
        }
        try {
            val code = conn.responseCode
            val remaining = conn.getHeaderField("X-RateLimit-Remaining")?.toIntOrNull()
            val resetEpoch = conn.getHeaderField("X-RateLimit-Reset")?.toLongOrNull()
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }
            GitHubHttpResponse(
                code = code,
                body = if (code in 200..299) body else null,
                rateLimitRemaining = remaining,
                rateLimitResetEpochSec = resetEpoch,
                errorDetail = if (code !in 200..299) body?.take(200) else null,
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

    private fun isNetworkException(e: Throwable): Boolean =
        e is UnknownHostException ||
            e is ConnectException ||
            e is NoRouteToHostException ||
            e is SocketTimeoutException ||
            e is IOException
}

object ApkUpdateInstaller {

    suspend fun downloadApk(
        context: Context,
        downloadUrl: String,
        versionLabel: String,
        onProgressPercent: (Int) -> Unit,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "apk_updates").apply { mkdirs() }
            dir.listFiles()?.forEach { old ->
                if (old.isFile && old.name.endsWith(".apk")) {
                    old.delete()
                }
            }
            val safeTag = versionLabel.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "latest" }
            val outFile = File(dir, "USB-Switcher-$safeTag.apk")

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
                    error("Release URL did not return a direct APK binary ($downloadUrl)")
                }
                val totalBytes = conn.contentLengthLong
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
                if (!outFile.exists() || outFile.length() < 10_000L) {
                    error("Downloaded APK file is incomplete (${outFile.length()} bytes)")
                }
                onProgressPercent(100)
                outFile
            } finally {
                conn.disconnect()
            }
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(true)
        } else {
            true
        }
    }

    fun buildInstallIntent(context: Context, apkFile: File): Intent {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile,
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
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
        val updateAvailable: Boolean,
        val checkedRepos: List<String>,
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
    val downloadProgressPercent: Int = 0,
    val downloadedApkPath: String? = null,
    val needsUnknownSourcesPermission: Boolean = false,
    val updateAvailable: Boolean = false,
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
    val errorKind: UpdateErrorKind = UpdateErrorKind.NONE,
    val lastHttpStatusCode: Int? = null,
    val rateLimitRemaining: Int? = null,
    val statusMessage: String? = null,
    val lastErrorWasManual: Boolean = false,
    val isNoticeDismissed: Boolean = false,
    val showUpdateDialog: Boolean = false,
)
