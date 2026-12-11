package com.example.update

import android.content.Context
import com.example.BuildConfig
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

object GitHubRepoConfig {
    const val OWNER = "tohid2025-cell"
    const val REPO = "Wifi-2.0"
    const val REPO_URL = "https://github.com/$OWNER/$REPO"
    const val RAW_APK_URL = "https://github.com/$OWNER/$REPO/raw/main/apk/USB-Switcher.apk"
    const val RELEASES_URL = "https://github.com/$OWNER/$REPO/releases"
    private const val API_BASE = "https://api.github.com/repos/$OWNER/$REPO"
    private const val PREFS_NAME = "usb_switcher_update_prefs"
    private const val KEY_AUTO_CHECK = "auto_check_updates"
    private const val KEY_SEEN_IDENTIFIER = "seen_update_identifier"
    private const val TIMEOUT_MS = 6000

    fun isAutoCheckEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CHECK, true)

    fun setAutoCheckEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_CHECK, enabled)
            .apply()
    }

    fun getSeenIdentifier(context: Context): String? =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SEEN_IDENTIFIER, null)

    fun setSeenIdentifier(context: Context, identifier: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SEEN_IDENTIFIER, identifier)
            .apply()
    }

    suspend fun checkLatestUpdate(context: Context): GitHubUpdateOutcome =
        withContext(Dispatchers.IO) {
            try {
                val releaseInfo = fetchLatestRelease()
                val apkCommitInfo = fetchLatestApkCommit()

                val bestId = releaseInfo?.identifier ?: apkCommitInfo?.sha
                val downloadUrl = releaseInfo?.apkDownloadUrl
                    ?: apkCommitInfo?.let { RAW_APK_URL }
                    ?: RELEASES_URL

                if (bestId == null) {
                    return@withContext GitHubUpdateOutcome.Error(
                        "No release or apk/USB-Switcher.apk found yet in $OWNER/$REPO.",
                    )
                }

                val seenId = getSeenIdentifier(context)
                val isNewerVersionTag = releaseInfo?.tagName?.let { tag ->
                    isTagNewerThanInstalled(tag, BuildConfig.VERSION_NAME)
                } ?: false

                val updateAvailable = when {
                    isNewerVersionTag && seenId != bestId -> true
                    seenId != null && seenId != bestId -> true
                    else -> false
                }

                // Store initial baseline quietly on first check so subsequent pushes trigger a badge
                if (seenId == null && !isNewerVersionTag) {
                    setSeenIdentifier(context, bestId)
                }

                GitHubUpdateOutcome.Success(
                    remoteIdentifier = bestId,
                    releaseTag = releaseInfo?.tagName,
                    commitShaShort = apkCommitInfo?.sha?.take(7),
                    commitMessage = apkCommitInfo?.message ?: releaseInfo?.title,
                    publishedAt = releaseInfo?.publishedAt ?: apkCommitInfo?.date,
                    downloadUrl = downloadUrl,
                    updateAvailable = updateAvailable,
                )
            } catch (e: Exception) {
                GitHubUpdateOutcome.Error(
                    e.message ?: "Failed to query GitHub repository $OWNER/$REPO",
                )
            }
        }

    private fun fetchLatestRelease(): ReleaseMetadata? {
        val response = httpGet("$API_BASE/releases/latest") ?: return null
        val json = JSONObject(response)
        val tagName = json.optString("tag_name").takeIf { it.isNotBlank() } ?: return null
        val publishedAt = json.optString("published_at").takeIf { it.isNotBlank() }
        val title = json.optString("name").takeIf { it.isNotBlank() }
        val htmlUrl = json.optString("html_url").takeIf { it.isNotBlank() }

        var apkUrl: String? = null
        val assets = json.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.optJSONObject(i) ?: continue
                val assetName = asset.optString("name")
                if (assetName.endsWith(".apk", ignoreCase = true)) {
                    apkUrl = asset.optString("browser_download_url").takeIf { it.isNotBlank() }
                    break
                }
            }
        }

        val id = "$tagName@${publishedAt ?: title ?: "release"}"
        return ReleaseMetadata(
            identifier = id,
            tagName = tagName,
            title = title,
            publishedAt = publishedAt,
            apkDownloadUrl = apkUrl ?: htmlUrl,
        )
    }

    private fun fetchLatestApkCommit(): CommitMetadata? {
        val apkCommitsRaw = httpGet("$API_BASE/commits?path=apk/USB-Switcher.apk&per_page=1")
            ?: httpGet("$API_BASE/commits?per_page=1")
            ?: return null

        val arr = JSONArray(apkCommitsRaw)
        if (arr.length() == 0) return null
        val first = arr.getJSONObject(0)
        val sha = first.optString("sha").takeIf { it.isNotBlank() } ?: return null
        val commitObj = first.optJSONObject("commit")
        val msg = commitObj?.optString("message")?.lineSequence()?.firstOrNull()?.trim()
        val date = commitObj?.optJSONObject("committer")?.optString("date")
            ?: commitObj?.optJSONObject("author")?.optString("date")
        return CommitMetadata(sha = sha, message = msg, date = date)
    }

    private fun httpGet(urlString: String): String? {
        val conn = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "USBSwitcher-Android/${BuildConfig.VERSION_NAME}")
        }
        return try {
            val code = conn.responseCode
            if (code in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                null
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun isTagNewerThanInstalled(tag: String, installedVersion: String): Boolean {
        val cleanTag = tag.removePrefix("v").removePrefix("V").trim()
        val cleanInstalled = installedVersion.trim()
        val tagParts = cleanTag.split(".").mapNotNull { it.toIntOrNull() }
        val installedParts = cleanInstalled.split(".").mapNotNull { it.toIntOrNull() }
        if (tagParts.isEmpty() || installedParts.isEmpty()) return false
        val maxLen = maxOf(tagParts.size, installedParts.size)
        for (i in 0 until maxLen) {
            val t = tagParts.getOrElse(i) { 0 }
            val c = installedParts.getOrElse(i) { 0 }
            if (t > c) return true
            if (t < c) return false
        }
        return false
    }

    private data class ReleaseMetadata(
        val identifier: String,
        val tagName: String,
        val title: String?,
        val publishedAt: String?,
        val apkDownloadUrl: String?,
    )

    private data class CommitMetadata(
        val sha: String,
        val message: String?,
        val date: String?,
    )
}

sealed interface GitHubUpdateOutcome {
    data class Success(
        val remoteIdentifier: String,
        val releaseTag: String?,
        val commitShaShort: String?,
        val commitMessage: String?,
        val publishedAt: String?,
        val downloadUrl: String,
        val updateAvailable: Boolean,
    ) : GitHubUpdateOutcome

    data class Error(val message: String) : GitHubUpdateOutcome
}

data class UpdateUiState(
    val autoCheckEnabled: Boolean = true,
    val isChecking: Boolean = false,
    val updateAvailable: Boolean = false,
    val remoteIdentifier: String? = null,
    val releaseTag: String? = null,
    val commitShaShort: String? = null,
    val commitMessage: String? = null,
    val publishedAt: String? = null,
    val downloadUrl: String = GitHubRepoConfig.RAW_APK_URL,
    val statusMessage: String? = null,
    val showUpdateDialog: Boolean = false,
)
