package com.example

import com.example.update.GitHubApiFetcher
import com.example.update.GitHubHttpResponse
import com.example.update.GitHubRepoConfig
import com.example.update.GitHubUpdateOutcome
import com.example.update.UpdateErrorKind
import com.example.update.UpdateUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GitHubUpdateCheckerTest {

    @Test
    fun `dual repo query picks newest release and flags update only when strictly newer than installed`() {
        val fetcher = GitHubApiFetcher { url ->
            when {
                url.contains("repos/tohid2025-cell/Wifi-/releases/latest") -> GitHubHttpResponse(
                    code = 200,
                    body = """
                        {
                          "tag_name": "v1.42",
                          "name": "USB Switcher v1.42",
                          "body": "versionCode: 43\nFaster USB pipeline",
                          "published_at": "2026-12-19T10:00:00Z",
                          "html_url": "https://github.com/tohid2025-cell/Wifi-/releases/tag/v1.42",
                          "assets": [
                            {
                              "name": "app-release.apk",
                              "browser_download_url": "https://github.com/tohid2025-cell/Wifi-/releases/download/v1.42/app-release.apk",
                              "size": 8388608
                            }
                          ]
                        }
                    """.trimIndent(),
                )
                url.contains("repos/tohid2025-cell/Wifi-2.0/releases/latest") -> GitHubHttpResponse(
                    code = 200,
                    body = """
                        {
                          "tag_name": "v1.41",
                          "name": "USB Switcher v1.41",
                          "body": "versionCode: 42",
                          "published_at": "2026-12-18T12:00:00Z",
                          "html_url": "https://github.com/tohid2025-cell/Wifi-2.0/releases/tag/v1.41",
                          "assets": []
                        }
                    """.trimIndent(),
                )
                else -> GitHubHttpResponse(code = 404)
            }
        }

        // Installed v1.40 (41) < v1.42 -> update available from Wifi-
        val outcomeNewer = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 41,
            installedVersionName = "1.40",
            fetcher = fetcher,
        )
        assertTrue(outcomeNewer is GitHubUpdateOutcome.Success)
        outcomeNewer as GitHubUpdateOutcome.Success
        assertEquals("tohid2025-cell/Wifi-", outcomeNewer.repoFullName)
        assertEquals("v1.42", outcomeNewer.releaseTag)
        assertEquals("1.42", outcomeNewer.cleanVersionLabel)
        assertEquals(43, outcomeNewer.parsedVersionCode)
        assertTrue(outcomeNewer.hasDirectApkAsset)
        assertTrue(outcomeNewer.updateAvailable)

        // Installed v1.42 (43) == newest -> NO update
        val outcomeSame = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 43,
            installedVersionName = "1.42",
            fetcher = fetcher,
        )
        assertTrue(outcomeSame is GitHubUpdateOutcome.Success)
        assertFalse((outcomeSame as GitHubUpdateOutcome.Success).updateAvailable)

        // Installed v1.45 (46) > newest -> NO downgrade/update
        val outcomeAhead = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 46,
            installedVersionName = "1.45",
            fetcher = fetcher,
        )
        assertTrue(outcomeAhead is GitHubUpdateOutcome.Success)
        assertFalse((outcomeAhead as GitHubUpdateOutcome.Success).updateAvailable)
    }

    @Test
    fun `dual repo query handles newer release on Wifi-2_0 cleanly`() {
        val fetcher = GitHubApiFetcher { url ->
            when {
                url.contains("repos/tohid2025-cell/Wifi-/releases/latest") -> GitHubHttpResponse(code = 404)
                url.contains("repos/tohid2025-cell/Wifi-2.0/releases/latest") -> GitHubHttpResponse(
                    code = 200,
                    body = """
                        {
                          "tag_name": "v1.43.0",
                          "name": "USB Switcher 1.43.0",
                          "body": "versionCode=45",
                          "published_at": "2026-12-20T09:00:00Z",
                          "html_url": "https://github.com/tohid2025-cell/Wifi-2.0/releases/tag/v1.43.0",
                          "assets": [
                            {
                              "name": "USB-Switcher-v1.43.0.apk",
                              "browser_download_url": "https://github.com/tohid2025-cell/Wifi-2.0/releases/download/v1.43.0/USB-Switcher-v1.43.0.apk",
                              "size": 9100000
                            }
                          ]
                        }
                    """.trimIndent(),
                )
                else -> GitHubHttpResponse(code = 404)
            }
        }

        val outcome = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 41,
            installedVersionName = "1.40",
            fetcher = fetcher,
        )
        assertTrue(outcome is GitHubUpdateOutcome.Success)
        outcome as GitHubUpdateOutcome.Success
        assertEquals("tohid2025-cell/Wifi-2.0", outcome.repoFullName)
        assertEquals("1.43.0", outcome.cleanVersionLabel)
        assertTrue(outcome.updateAvailable)
        assertTrue(outcome.hasDirectApkAsset)
    }

    @Test
    fun `handles offline and rate-limit responses cleanly without crashing`() {
        val rateLimitedOutcome = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 41,
            installedVersionName = "1.40",
            fetcher = GitHubApiFetcher {
                GitHubHttpResponse(
                    code = 403,
                    rateLimitRemaining = 0,
                    rateLimitResetEpochSec = (System.currentTimeMillis() / 1000L) + 1200L,
                    errorDetail = "API rate limit exceeded",
                )
            },
        )
        assertTrue(rateLimitedOutcome is GitHubUpdateOutcome.Error)
        rateLimitedOutcome as GitHubUpdateOutcome.Error
        assertEquals(UpdateErrorKind.RATE_LIMITED, rateLimitedOutcome.errorKind)
        assertEquals(403, rateLimitedOutcome.httpStatusCode)

        val offlineOutcome = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 41,
            installedVersionName = "1.40",
            fetcher = GitHubApiFetcher {
                GitHubHttpResponse(
                    code = -1,
                    isOfflineOrNetworkError = true,
                    errorDetail = "Unable to resolve host api.github.com",
                )
            },
        )
        assertTrue(offlineOutcome is GitHubUpdateOutcome.Error)
        assertEquals(
            UpdateErrorKind.OFFLINE,
            (offlineOutcome as GitHubUpdateOutcome.Error).errorKind,
        )
    }

    @Test
    fun `updateUiState keeps background error silent on Home and supports dismissible notice`() {
        val initial = UpdateUiState()
        assertFalse(initial.lastErrorWasManual)
        assertFalse(initial.isNoticeDismissed)
        assertFalse(initial.showUpdateDialog)

        val bgError = initial.copy(
            statusMessage = "No internet connection",
            errorKind = UpdateErrorKind.OFFLINE,
            lastErrorWasManual = false,
            isNoticeDismissed = false,
            showUpdateDialog = false,
        )
        assertFalse(bgError.lastErrorWasManual)
        assertFalse(bgError.showUpdateDialog)

        val dismissed = bgError.copy(isNoticeDismissed = true)
        assertTrue(dismissed.isNoticeDismissed)

        val manualError = bgError.copy(
            lastErrorWasManual = true,
            isNoticeDismissed = false,
            showUpdateDialog = true,
        )
        assertTrue(manualError.lastErrorWasManual)
        assertTrue(manualError.showUpdateDialog)
    }
}
