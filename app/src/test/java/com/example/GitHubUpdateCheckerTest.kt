package com.example

import android.content.Context
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import com.example.update.ApkInstallDiagnostics
import com.example.update.ApkInstallVerifier
import com.example.update.ApkUpdateInstaller
import com.example.update.GitHubApiFetcher
import com.example.update.GitHubHttpResponse
import com.example.update.GitHubRepoConfig
import com.example.update.GitHubUpdateOutcome
import com.example.update.ParsedApkMetadata
import com.example.update.RemoteReleaseCandidate
import com.example.update.UpdateErrorKind
import com.example.update.UpdateUiState
import com.example.update.UpdateVersionComparator
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class GitHubUpdateCheckerTest {

    @Test
    fun `checks ONLY tohid2025-cell Wifi- repository and ignores Wifi-2_0`() {
        assertEquals(listOf("tohid2025-cell/Wifi-"), GitHubRepoConfig.TRACKED_REPOS)
        assertEquals("tohid2025-cell/Wifi-", GitHubRepoConfig.PRIMARY_REPO)

        val requestedUrls = mutableListOf<String>()
        val fetcher = GitHubApiFetcher { url ->
            requestedUrls += url
            GitHubHttpResponse(
                code = 200,
                body = """
                    {
                      "tag_name": "v1.43",
                      "name": "USB Switcher v1.43",
                      "body": "versionCode: 44\napkSha256: aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\nFaster USB pipeline",
                      "published_at": "2026-12-19T10:00:00Z",
                      "html_url": "https://github.com/tohid2025-cell/Wifi-/releases/tag/v1.43",
                      "assets": [
                        {
                          "name": "USB-Switcher-v1.43.apk",
                          "browser_download_url": "https://github.com/tohid2025-cell/Wifi-/releases/download/v1.43/USB-Switcher-v1.43.apk",
                          "size": 8388608
                        }
                      ]
                    }
                """.trimIndent(),
            )
        }

        val outcomeNewer = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 43,
            installedVersionName = "1.42",
            fetcher = fetcher,
        )
        assertEquals(
            listOf(
                GitHubRepoConfig.UPDATE_JSON_URL,
                GitHubRepoConfig.LATEST_RELEASE_REDIRECT_URL,
                "https://api.github.com/repos/tohid2025-cell/Wifi-/releases/latest",
            ),
            requestedUrls,
        )
        assertTrue(requestedUrls.all { it.contains("tohid2025-cell/Wifi-") })
        assertFalse(requestedUrls.any { it.contains("Wifi-2.0") })

        assertTrue(outcomeNewer is GitHubUpdateOutcome.Success)
        outcomeNewer as GitHubUpdateOutcome.Success
        assertEquals("tohid2025-cell/Wifi-", outcomeNewer.repoFullName)
        assertEquals("v1.43", outcomeNewer.releaseTag)
        assertEquals("1.43", outcomeNewer.cleanVersionLabel)
        assertEquals(44, outcomeNewer.parsedVersionCode)
        assertEquals(
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            outcomeNewer.expectedApkSha256,
        )
        assertTrue(outcomeNewer.hasDirectApkAsset)
        assertTrue(outcomeNewer.updateAvailable)
    }

    @Test
    fun `version comparison flags newer semver or higher versionCode and rejects equal or older`() {
        val candidateV143 = RemoteReleaseCandidate(
            repoFullName = "tohid2025-cell/Wifi-",
            tagName = "v1.43",
            releaseName = "v1.43",
            releaseNotes = null,
            publishedAt = "2026-12-19T10:00:00Z",
            parsedVersionCode = 44,
            semverParts = UpdateVersionComparator.parseSemverParts("v1.43"),
            apkDownloadUrl = "https://example.invalid/app.apk",
            htmlUrl = null,
            apkAssetName = "app.apk",
            apkSizeBytes = 1000L,
        )
        assertTrue(UpdateVersionComparator.isNewerThanInstalled(candidateV143, 43, "1.42"))
        assertFalse(UpdateVersionComparator.isNewerThanInstalled(candidateV143, 44, "1.43"))
        assertFalse(UpdateVersionComparator.isNewerThanInstalled(candidateV143, 46, "1.45"))

        val sameSemverHigherBuild = candidateV143.copy(
            tagName = "v1.42",
            semverParts = UpdateVersionComparator.parseSemverParts("v1.42"),
            parsedVersionCode = 44,
        )
        assertTrue(UpdateVersionComparator.isNewerThanInstalled(sameSemverHigherBuild, 43, "1.42"))
        assertFalse(UpdateVersionComparator.isNewerThanInstalled(sameSemverHigherBuild, 44, "1.42"))
    }

    @Test
    fun `certificate signature comparison detects matching vs mismatched signing keys`() {
        val fpA = "FA:3E:80:DF:63:92:93:15:CF:44:82:D1:41:7E:5B:04:88:0E:66:31:19:1C:30:DB:DD:A3:C9:11:9B:15:55:34"
        val fpANoColonLower = "fa3e80df63929315cf4482d1417e5b04880e6631191c30dbdda3c9119b155534"
        val fpB = "11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00"

        val matchRes = ApkInstallVerifier.compareSigningCertificates(
            installedCertsRaw = setOf(fpA),
            downloadedCertsRaw = setOf(fpANoColonLower),
        )
        assertTrue(matchRes.matches)
        assertFalse(matchRes.mismatchDetected)

        val mismatchRes = ApkInstallVerifier.compareSigningCertificates(
            installedCertsRaw = setOf(fpA),
            downloadedCertsRaw = setOf(fpB),
        )
        assertFalse(mismatchRes.matches)
        assertTrue(mismatchRes.mismatchDetected)
        assertEquals(
            "Signed with a different key. Uninstall once, then install; later updates work in-app",
            mismatchRes.message,
        )
    }

    @Test
    fun `pre-install verification validates size sha256 cert versionCode and free storage individually`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val tempApk = File(context.cacheDir, "test_update.apk")
        java.util.zip.ZipOutputStream(java.io.FileOutputStream(tempApk)).use { zos ->
            zos.putNextEntry(java.util.zip.ZipEntry("AndroidManifest.xml"))
            zos.write("APK_PAYLOAD_BYTES_FOR_HASH_TEST".repeat(500).toByteArray())
            zos.closeEntry()
        }
        val expectedSha = ApkInstallVerifier.computeFileSha256Hex(tempApk)!!
        val expectedSize = tempApk.length()
        val certA = "FA:3E:80:DF:63:92:93:15:CF:44:82:D1:41:7E:5B:04:88:0E:66:31:19:1C:30:DB:DD:A3:C9:11:9B:15:55:34"
        val certB = "00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:AA:BB:CC:DD:EE:FF"

        val metaOk = ParsedApkMetadata(
            packageName = context.packageName,
            versionCode = 44L,
            versionName = "1.43",
            signingCertSha256 = setOf(certA),
        )

        val allGood = ApkInstallVerifier.verifyPreInstall(
            context = context,
            apkFile = tempApk,
            expectedAssetSizeBytes = expectedSize,
            expectedSha256 = expectedSha,
            installedVersionCode = 43L,
            installedCerts = setOf(certA),
            archiveMetadata = metaOk,
            availableStorageBytes = 500L * 1024L * 1024L,
            canRequestPackageInstalls = true,
        )
        assertTrue(allGood.passed)
        assertNull(allGood.failingCheckId)

        val badSize = ApkInstallVerifier.verifyPreInstall(
            context = context,
            apkFile = tempApk,
            expectedAssetSizeBytes = expectedSize + 128L,
            expectedSha256 = expectedSha,
            installedVersionCode = 43L,
            installedCerts = setOf(certA),
            archiveMetadata = metaOk,
            availableStorageBytes = 500L * 1024L * 1024L,
            canRequestPackageInstalls = true,
        )
        assertFalse(badSize.passed)
        assertEquals("file_size", badSize.failingCheckId)

        val badSha = ApkInstallVerifier.verifyPreInstall(
            context = context,
            apkFile = tempApk,
            expectedAssetSizeBytes = expectedSize,
            expectedSha256 = "f".repeat(64),
            installedVersionCode = 43L,
            installedCerts = setOf(certA),
            archiveMetadata = metaOk,
            availableStorageBytes = 500L * 1024L * 1024L,
            canRequestPackageInstalls = true,
        )
        assertFalse(badSha.passed)
        assertEquals("sha256", badSha.failingCheckId)

        val badCert = ApkInstallVerifier.verifyPreInstall(
            context = context,
            apkFile = tempApk,
            expectedAssetSizeBytes = expectedSize,
            expectedSha256 = expectedSha,
            installedVersionCode = 43L,
            installedCerts = setOf(certA),
            archiveMetadata = metaOk.copy(signingCertSha256 = setOf(certB)),
            availableStorageBytes = 500L * 1024L * 1024L,
            canRequestPackageInstalls = true,
        )
        assertFalse(badCert.passed)
        assertEquals("signing_cert", badCert.failingCheckId)
        assertTrue(badCert.signingKeyMismatch)
        assertEquals(ApkInstallVerifier.DIFFERENT_SIGNING_KEY_MESSAGE, badCert.firstFailureMessage)

        val badVersion = ApkInstallVerifier.verifyPreInstall(
            context = context,
            apkFile = tempApk,
            expectedAssetSizeBytes = expectedSize,
            expectedSha256 = expectedSha,
            installedVersionCode = 43L,
            installedCerts = setOf(certA),
            archiveMetadata = metaOk.copy(versionCode = 43L),
            availableStorageBytes = 500L * 1024L * 1024L,
            canRequestPackageInstalls = true,
        )
        assertFalse(badVersion.passed)
        assertEquals("version_code", badVersion.failingCheckId)

        val lowStorage = ApkInstallVerifier.verifyPreInstall(
            context = context,
            apkFile = tempApk,
            expectedAssetSizeBytes = expectedSize,
            expectedSha256 = expectedSha,
            installedVersionCode = 43L,
            installedCerts = setOf(certA),
            archiveMetadata = metaOk,
            availableStorageBytes = 1024L * 1024L,
            canRequestPackageInstalls = true,
        )
        assertFalse(lowStorage.passed)
        assertEquals("free_storage", lowStorage.failingCheckId)
    }

    @Test
    fun `packageInstaller failure ranking shows unknown sources ONLY when permission is false`() {
        val conflictSignedReport = ApkInstallDiagnostics.analyzeInstallFailure(
            preCheck = null,
            installerStatus = PackageInstaller.STATUS_FAILURE_CONFLICT,
            installerStatusMessage = "INSTALL_FAILED_UPDATE_INCOMPATIBLE: signatures do not match",
            canRequestPackageInstalls = true,
        )
        assertFalse(conflictSignedReport.rankedCauses.any { it.id == "apk_install_permission" })
        assertEquals("apk_signing_key_mismatch", conflictSignedReport.rankedCauses.first().id)

        val missingPermReport = ApkInstallDiagnostics.analyzeInstallFailure(
            preCheck = null,
            installerStatus = PackageInstaller.STATUS_FAILURE,
            installerStatusMessage = "Unknown sources blocked",
            canRequestPackageInstalls = false,
        )
        assertTrue(missingPermReport.rankedCauses.any { it.id == "apk_install_permission" })

        val storageReport = ApkInstallDiagnostics.analyzeInstallFailure(
            preCheck = null,
            installerStatus = PackageInstaller.STATUS_FAILURE_STORAGE,
            installerStatusMessage = "INSTALL_FAILED_INSUFFICIENT_STORAGE",
            canRequestPackageInstalls = true,
        )
        assertFalse(storageReport.rankedCauses.any { it.id == "apk_install_permission" })
        assertEquals("apk_insufficient_storage", storageReport.rankedCauses.first().id)
    }

    @Test
    fun `handles offline and rate-limit responses cleanly without crashing`() {
        val rateLimitedOutcome = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 43,
            installedVersionName = "1.42",
            fetcher = GitHubApiFetcher {
                GitHubHttpResponse(
                    code = 403,
                    rateLimitRemaining = 0,
                    rateLimitResetEpochSec = (System.currentTimeMillis() / 1000L) + 1200L,
                    errorDetail = "API rate limit exceeded",
                )
            },
        )
        assertTrue(rateLimitedOutcome is GitHubUpdateOutcome.RateLimited)
        rateLimitedOutcome as GitHubUpdateOutcome.RateLimited
        assertEquals(403, rateLimitedOutcome.httpStatusCode)
        assertEquals(0, rateLimitedOutcome.rateLimitRemaining)
        assertTrue(rateLimitedOutcome.remainingMinutes >= 1L)
        assertTrue(rateLimitedOutcome.message.startsWith("Too many checks. Will check again in "))

        val offlineOutcome = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 43,
            installedVersionName = "1.42",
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
    fun `updateUiState keeps background error silent and Updated banner tracks upgraded version`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        GitHubRepoConfig.clearUpdatedBanner(context)
        GitHubRepoConfig.recordPendingUpdateTarget(context, 43, "1.42")
        val updatedLabel = GitHubRepoConfig.detectUpdatedVersionBanner(
            context = context,
            installedVersionCode = 43,
            installedVersionName = "1.42",
        )
        assertEquals("v1.42", updatedLabel)

        val initial = UpdateUiState(updatedToVersionLabel = updatedLabel)
        assertEquals("v1.42", initial.updatedToVersionLabel)
        assertFalse(initial.lastErrorWasManual)
        assertFalse(initial.isNoticeDismissed)
        assertFalse(initial.showUpdateDialog)

        val afterClear = initial.copy(
            errorKind = UpdateErrorKind.NONE,
            installFailureReport = null,
            statusMessage = "Updated to v1.42",
        )
        assertNull(afterClear.installFailureReport)
        assertNotNull(afterClear.updatedToVersionLabel)
    }

    @Test
    fun `apkUpdateInstaller computes cache size formats bytes and deletes apk_updates cleanly`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ApkUpdateInstaller.cleanupUpdateCache(context)
        assertEquals(0L, ApkUpdateInstaller.getUpdateCacheSizeBytes(context))
        assertEquals("0 B", ApkUpdateInstaller.formatCacheSizeBytes(0L))
        assertEquals("512 B", ApkUpdateInstaller.formatCacheSizeBytes(512L))
        assertEquals("2.0 KB", ApkUpdateInstaller.formatCacheSizeBytes(2048L))
        assertEquals("1.50 MB", ApkUpdateInstaller.formatCacheSizeBytes((1.5 * 1024 * 1024).toLong()))

        val cacheDir = ApkUpdateInstaller.updateCacheDir(context).apply { mkdirs() }
        val dummyApk = File(cacheDir, "USB-Switcher-v1.42.apk").apply { writeBytes(ByteArray(4096) { 0x5A }) }
        val nestedDir = File(cacheDir, "partial").apply { mkdirs() }
        File(nestedDir, "chunk.tmp").writeBytes(ByteArray(1024) { 0x11 })

        assertTrue(dummyApk.exists())
        assertEquals(5120L, ApkUpdateInstaller.getUpdateCacheSizeBytes(context))

        val freed = ApkUpdateInstaller.cleanupUpdateCache(context)
        assertEquals(5120L, freed)
        assertEquals(0L, ApkUpdateInstaller.getUpdateCacheSizeBytes(context))
        assertFalse(dummyApk.exists())
        assertFalse(nestedDir.exists())
    }
}
