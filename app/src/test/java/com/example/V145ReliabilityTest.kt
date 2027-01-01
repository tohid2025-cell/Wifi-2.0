package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.update.ApkInstallVerifier
import com.example.update.GitHubRepoConfig
import com.example.update.ParsedApkMetadata
import com.example.update.UpdateCooldownState
import com.example.update.UpdateCooldownStateMachine
import com.example.usb.ExitReasonMapper
import com.example.usb.ExitReasonNotice
import com.example.usb.PlainErrorFormatter
import com.example.usb.ScanResultCache
import com.example.usb.ScannedWifiNetwork
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class V145ReliabilityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createValidZipApk(name: String): File {
        val file = tempFolder.newFile(name)
        ZipOutputStream(FileOutputStream(file)).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(ByteArray(32) { 0x01 })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("classes.dex"))
            zos.write(ByteArray(64) { 0x02 })
            zos.closeEntry()
        }
        return file
    }

    @Test
    fun `signature selector falls back from apkContentsSigners to history to legacy`() {
        val contentSig = byteArrayOf(1, 2, 3)
        val historySig = byteArrayOf(4, 5, 6)
        val legacySig = byteArrayOf(7, 8, 9)

        assertEquals(
            listOf(contentSig),
            ApkInstallVerifier.selectSignerByteArrays(
                apkContentsSigners = listOf(contentSig),
                signingCertificateHistory = listOf(historySig),
                legacySignatures = listOf(legacySig),
            ),
        )
        assertEquals(
            listOf(historySig),
            ApkInstallVerifier.selectSignerByteArrays(
                apkContentsSigners = emptyList(),
                signingCertificateHistory = listOf(historySig),
                legacySignatures = listOf(legacySig),
            ),
        )
        assertEquals(
            listOf(legacySig),
            ApkInstallVerifier.selectSignerByteArrays(
                apkContentsSigners = null,
                signingCertificateHistory = emptyList(),
                legacySignatures = listOf(legacySig),
            ),
        )
        assertTrue(
            ApkInstallVerifier.selectSignerByteArrays(
                apkContentsSigners = emptyList(),
                signingCertificateHistory = emptyList(),
                legacySignatures = null,
            ).isEmpty(),
        )
    }

    @Test
    fun `zip apk validation rejects html and missing manifest and accepts valid apk zip`() {
        val htmlFile = tempFolder.newFile("bad.apk").apply {
            writeText("<html><body>404 Not Found</body></html>")
        }
        val htmlCheck = ApkInstallVerifier.isValidZipApk(htmlFile)
        assertFalse(htmlCheck.valid)
        assertFalse(htmlCheck.hasZipMagic)
        assertTrue(htmlCheck.reason.contains(ApkInstallVerifier.INCOMPLETE_DOWNLOAD_MESSAGE))

        val noManifestZip = tempFolder.newFile("nomanifest.apk")
        ZipOutputStream(FileOutputStream(noManifestZip)).use { zos ->
            zos.putNextEntry(ZipEntry("README.txt"))
            zos.write("hello".toByteArray())
            zos.closeEntry()
        }
        val noManifestCheck = ApkInstallVerifier.isValidZipApk(noManifestZip)
        assertFalse(noManifestCheck.valid)
        assertTrue(noManifestCheck.hasZipMagic)
        assertFalse(noManifestCheck.hasAndroidManifest)

        val validApk = createValidZipApk("valid.apk")
        val okCheck = ApkInstallVerifier.isValidZipApk(validApk)
        assertTrue(okCheck.valid)
        assertTrue(okCheck.hasZipMagic)
        assertTrue(okCheck.hasAndroidManifest)
    }

    @Test
    fun `unreadable cert warns instead of blocking valid zip apk`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val validApk = createValidZipApk("unreadable_cert.apk")
        val result = ApkInstallVerifier.verifyPreInstall(
            context = ctx,
            apkFile = validApk,
            expectedAssetSizeBytes = validApk.length(),
            expectedSha256 = null,
            installedPackageName = ctx.packageName,
            installedVersionCode = 45L,
            installedCerts = setOf("fa:3e:80:df:63:92:93:15:cf:44:82:d1:41:7e:5b:04:88:0e:66:31:19:1c:30:db:dd:a3:c9:11:9b:15:55:34"),
            archiveMetadata = ParsedApkMetadata(
                packageName = ctx.packageName,
                versionCode = 46L,
                versionName = "1.45",
                signingCertSha256 = emptySet(),
            ),
            availableStorageBytes = 200L * 1024L * 1024L,
            canRequestPackageInstalls = true,
        )
        assertTrue("Unreadable cert must warn, not block install", result.passed)
        assertTrue(result.certUnreadableWarning)
        assertNotNull(result.warningMessage)
    }

    @Test
    fun `update cooldown state machine waits 3 min then 5 min then clears when ready`() {
        val now = 1_000_000L
        val first = UpdateCooldownStateMachine.onAssetNotReady(UpdateCooldownState(), now)
        assertTrue(first.isComingSoon)
        assertEquals(1, first.retryCount)
        assertEquals(180L, first.remainingSec)
        assertEquals("3:00", UpdateCooldownStateMachine.formatCountdown(first.remainingSec))

        val (mid, midExpired) = UpdateCooldownStateMachine.tick(first, now + 60_000L)
        assertFalse(midExpired)
        assertEquals(120L, mid.remainingSec)
        assertEquals("2:00", UpdateCooldownStateMachine.formatCountdown(mid.remainingSec))

        val (done1, expired1) = UpdateCooldownStateMachine.tick(first, now + 180_001L)
        assertTrue(expired1)
        assertEquals(0L, done1.remainingSec)

        val second = UpdateCooldownStateMachine.onAssetNotReady(first, now + 181_000L)
        assertEquals(2, second.retryCount)
        assertEquals(300L, second.remainingSec)
        assertEquals("5:00", UpdateCooldownStateMachine.formatCountdown(second.remainingSec))

        val ready = UpdateCooldownStateMachine.onAssetReady()
        assertFalse(ready.isComingSoon)
        assertEquals(0, ready.retryCount)
        assertEquals(0L, ready.remainingSec)
    }

    @Test
    fun `parseReleaseJson marks assetReady false when state is not uploaded or size is zero`() {
        val uploadingJson = """
            {
              "tag_name": "v1.46",
              "name": "v1.46",
              "body": "versionCode: 47",
              "assets": [
                {
                  "name": "USB-Switcher-v1.46.apk",
                  "browser_download_url": "https://example.com/app.apk",
                  "size": 123456,
                  "state": "starter"
                }
              ]
            }
        """.trimIndent()
        val c1 = GitHubRepoConfig.parseReleaseJson("tohid2025-cell/Wifi-", uploadingJson)
        assertNotNull(c1)
        assertFalse(c1!!.assetReady)

        val uploadedJson = uploadingJson.replace("\"starter\"", "\"uploaded\"")
        val c2 = GitHubRepoConfig.parseReleaseJson("tohid2025-cell/Wifi-", uploadedJson)
        assertNotNull(c2)
        assertTrue(c2!!.assetReady)

        val zeroSizeJson = uploadedJson.replace("123456", "0")
        val c3 = GitHubRepoConfig.parseReleaseJson("tohid2025-cell/Wifi-", zeroSizeJson)
        assertNotNull(c3)
        assertFalse(c3!!.assetReady)
    }

    @Test
    fun `exit reason mapper produces plain language reasons for api 30 and legacy`() {
        val (anr, anrAb) = ExitReasonMapper.mapApi30Reason(ExitReasonMapper.REASON_ANR)
        assertTrue(anrAb)
        assertTrue(anr.contains("stopped responding"))

        val (lmk, lmkAb) = ExitReasonMapper.mapApi30Reason(ExitReasonMapper.REASON_LOW_MEMORY)
        assertTrue(lmkAb)
        assertTrue(lmk.contains("out of memory"))

        val (crash, crashAb) = ExitReasonMapper.mapApi30Reason(ExitReasonMapper.REASON_CRASH)
        assertTrue(crashAb)
        assertTrue(crash.contains("unexpected app error"))

        val (upd, updAb) = ExitReasonMapper.mapApi30Reason(ExitReasonMapper.REASON_PACKAGE_UPDATED)
        assertFalse(updAb)
        assertTrue(upd.contains("updated"))

        val (legacyCrash, legacyCrashAb) = ExitReasonMapper.mapLegacyExit(
            hadCrashTrace = true,
            wasCleanShutdown = false,
            stuckStage = null,
        )
        assertTrue(legacyCrashAb)
        assertTrue(legacyCrash.contains("unexpected app error"))

        val (_, legacyCleanAb) = ExitReasonMapper.mapLegacyExit(
            hadCrashTrace = false,
            wasCleanShutdown = true,
            stuckStage = null,
        )
        assertFalse(legacyCleanAb)

        val notice = ExitReasonNotice(
            plainReason = lmk,
            lastStep = "Starting VPN tunnel",
            timestampMs = 1_700_000_000_000L,
            rawDetails = "ReasonCode: 3",
            isAbnormal = true,
        )
        assertEquals(
            "Last time the app closed because: the system ran out of memory (during: Starting VPN tunnel)",
            notice.formatBannerText(),
        )
    }

    @Test
    fun `scan result cache round trips networks without storing passwords`() {
        val list = listOf(
            ScannedWifiNetwork(
                ssid = "HomeWiFi",
                bssid = "AA:BB:CC:DD:EE:FF",
                channel = 6,
                rssiDbm = -54,
                isSecured = true,
                hasSavedPassword = true,
            ),
        )
        val json = ScanResultCache.serialize(list)
        assertFalse(json.contains("password\""))
        assertFalse(json.contains("passphrase"))
        val restored = ScanResultCache.deserialize(json)
        assertEquals(1, restored.size)
        assertEquals("HomeWiFi", restored.first().ssid)
        assertEquals(6, restored.first().channel)
        assertEquals(-54, restored.first().rssiDbm)
        assertTrue(restored.first().hasSavedPassword)
    }

    @Test
    fun `plain error formatter covers new v1_45 messages`() {
        assertEquals(
            "Update file is incomplete, try downloading again.",
            PlainErrorFormatter.toPlainMessage("Download incomplete, try again (missing AndroidManifest.xml)"),
        )
        assertEquals(
            "App closed because the system ran out of memory.",
            PlainErrorFormatter.toPlainMessage("REASON_LOW_MEMORY (LMK)"),
        )
        assertEquals(
            "App closed because it stopped responding.",
            PlainErrorFormatter.toPlainMessage("REASON_ANR timeout"),
        )
    }
}
