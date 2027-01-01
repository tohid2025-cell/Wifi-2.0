package com.example

import android.content.Context
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import com.example.update.ApkInstallDiagnostics
import com.example.update.ApkInstallVerifier
import com.example.update.ParsedApkMetadata
import com.example.usb.BackgroundPersistencePolicy
import com.example.usb.BackgroundPersistencePrefs
import com.example.usb.FloatingBubblePolicy
import com.example.usb.FloatingBubbleStyle
import com.example.usb.FloatingBubbleVisibilityMode
import com.example.usb.OneTapReadyPolicy
import com.example.usb.PlainErrorFormatter
import com.example.usb.SessionConnectionState
import com.example.usb.VpnBridgeState
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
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
class V146FeaturesTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `unreadable certificate warns and allows install without claiming different key`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apkFile = createMinimalValidApkZip(tempFolder.newFile("update_unreadable.apk"))
        val installedCert = "AA".repeat(32)

        val result = ApkInstallVerifier.verifyPreInstall(
            context = context,
            apkFile = apkFile,
            expectedAssetSizeBytes = apkFile.length(),
            expectedSha256 = ApkInstallVerifier.computeFileSha256Hex(apkFile),
            installedPackageName = context.packageName,
            installedVersionCode = 46L,
            installedCerts = setOf(installedCert),
            archiveMetadata = ParsedApkMetadata(
                packageName = context.packageName,
                versionCode = 47L,
                versionName = "1.46",
                signingCertSha256 = emptySet(),
            ),
            availableStorageBytes = 512L * 1024L * 1024L,
            canRequestPackageInstalls = true,
        )

        assertTrue("Unreadable cert must not block install", result.passed)
        assertFalse("Unreadable cert must never flag signingKeyMismatch", result.signingKeyMismatch)
        assertTrue("Unreadable cert must set certUnreadableWarning", result.certUnreadableWarning)
        assertEquals(
            "Could not verify the signature, Android will verify it during install",
            result.warningMessage,
        )
        assertFalse(
            "Warning must not say different key",
            result.warningMessage.orEmpty().contains("different key", ignoreCase = true),
        )
    }

    @Test
    fun `unreadable certificate with missing installed cert falls back to known release key or warns`() {
        val knownMatch = ApkInstallVerifier.compareSigningCertificates(
            installedCertsRaw = emptySet(),
            downloadedCertsRaw = setOf(ApkInstallVerifier.KNOWN_RELEASE_CERT_SHA256),
        )
        assertTrue(knownMatch.matches)
        assertFalse(knownMatch.mismatchDetected)

        val unknownCert = ApkInstallVerifier.compareSigningCertificates(
            installedCertsRaw = emptySet(),
            downloadedCertsRaw = setOf("BB".repeat(32)),
        )
        assertFalse(unknownCert.matches)
        assertFalse(unknownCert.mismatchDetected)
        assertEquals(ApkInstallVerifier.CERT_UNREADABLE_WARNING_MESSAGE, unknownCert.message)
    }

    @Test
    fun `true signing key mismatch blocks install and reports different signing key`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val apkFile = createMinimalValidApkZip(tempFolder.newFile("update_mismatch.apk"))
        val result = ApkInstallVerifier.verifyPreInstall(
            context = context,
            apkFile = apkFile,
            expectedAssetSizeBytes = apkFile.length(),
            expectedSha256 = null,
            installedPackageName = context.packageName,
            installedVersionCode = 46L,
            installedCerts = setOf("11".repeat(32)),
            archiveMetadata = ParsedApkMetadata(
                packageName = context.packageName,
                versionCode = 47L,
                versionName = "1.46",
                signingCertSha256 = setOf("22".repeat(32)),
            ),
            availableStorageBytes = 512L * 1024L * 1024L,
            canRequestPackageInstalls = true,
        )

        assertFalse(result.passed)
        assertTrue(result.signingKeyMismatch)
        assertEquals(ApkInstallVerifier.DIFFERENT_SIGNING_KEY_MESSAGE, result.firstFailureMessage)
    }

    @Test
    fun `plain error formatter and diagnostics do not claim different key for unreadable cert`() {
        val plain = PlainErrorFormatter.toPlainMessage(ApkInstallVerifier.CERT_UNREADABLE_WARNING_MESSAGE)
        assertEquals(ApkInstallVerifier.CERT_UNREADABLE_WARNING_MESSAGE, plain)
        assertFalse(plain.contains("different", ignoreCase = true))

        val plainFromLegacyText = PlainErrorFormatter.toPlainMessage("Could not read the update signing certificate")
        assertFalse(plainFromLegacyText.contains("different", ignoreCase = true))

        val report = ApkInstallDiagnostics.analyzeInstallFailure(
            preCheck = null,
            installerStatus = PackageInstaller.STATUS_FAILURE_ABORTED,
            installerStatusMessage = "User cancelled or different key text",
            canRequestPackageInstalls = true,
            fallbackErrorText = ApkInstallVerifier.CERT_UNREADABLE_WARNING_MESSAGE,
        )
        assertTrue(
            "Non-conflict failure must not emit apk_signing_key_mismatch",
            report.rankedCauses.none { it.id == "apk_signing_key_mismatch" },
        )
    }

    @Test
    fun `apk signing block parser reads v2 and v3 scheme certificates and returns empty when absent`() {
        val plainZip = createMinimalValidApkZip(tempFolder.newFile("plain.apk"))
        assertTrue(ApkInstallVerifier.readSigningCertsFromApkSigningBlock(plainZip).isEmpty())

        val fakeCertV2 = byteArrayOf(0x30, 0x06, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06)
        val v2Apk = createApkZipWithSigningBlock(
            file = tempFolder.newFile("signed_v2.apk"),
            schemeId = 0x7109871a,
            certBytes = fakeCertV2,
        )
        val expectedV2 = ApkInstallVerifier.sha256CertFingerprint(fakeCertV2)
        assertEquals(setOf(expectedV2), ApkInstallVerifier.readSigningCertsFromApkSigningBlock(v2Apk))

        val fakeCertV3 = byteArrayOf(0x30, 0x06, 0x0A, 0x0B, 0x0C, 0x0D, 0x0E, 0x0F)
        val v3Apk = createApkZipWithSigningBlock(
            file = tempFolder.newFile("signed_v3.apk"),
            schemeId = 0xf05368c0.toInt(),
            certBytes = fakeCertV3,
        )
        val expectedV3 = ApkInstallVerifier.sha256CertFingerprint(fakeCertV3)
        assertEquals(setOf(expectedV3), ApkInstallVerifier.readSigningCertsFromApkSigningBlock(v3Apk))
    }

    @Test
    fun `floating bubble visibility modes size clamping styles hysteresis and prefs round trip`() {
        // Visibility mode: ONLY_WHEN_DONGLE_CONNECTED
        assertFalse(
            FloatingBubblePolicy.shouldShowBubble(
                enabled = true,
                mode = FloatingBubbleVisibilityMode.ONLY_WHEN_DONGLE_CONNECTED,
                sessionState = SessionConnectionState.IDLE,
                vpnState = VpnBridgeState.IDLE,
                canDrawOverlays = true,
            ),
        )
        assertTrue(
            FloatingBubblePolicy.shouldShowBubble(
                enabled = true,
                mode = FloatingBubbleVisibilityMode.ONLY_WHEN_DONGLE_CONNECTED,
                sessionState = SessionConnectionState.CONNECTED,
                vpnState = VpnBridgeState.IDLE,
                canDrawOverlays = true,
            ),
        )

        // Visibility mode: ONLY_WHEN_VPN_ACTIVE
        assertFalse(
            FloatingBubblePolicy.shouldShowBubble(
                enabled = true,
                mode = FloatingBubbleVisibilityMode.ONLY_WHEN_VPN_ACTIVE,
                sessionState = SessionConnectionState.CONNECTED,
                vpnState = VpnBridgeState.IDLE,
                canDrawOverlays = true,
            ),
        )
        assertTrue(
            FloatingBubblePolicy.shouldShowBubble(
                enabled = true,
                mode = FloatingBubbleVisibilityMode.ONLY_WHEN_VPN_ACTIVE,
                sessionState = SessionConnectionState.CONNECTED,
                vpnState = VpnBridgeState.ACTIVE,
                canDrawOverlays = true,
            ),
        )

        // Visibility mode: ALWAYS_ON (even when disconnected; hidden only if disabled or no overlay permission)
        assertTrue(
            FloatingBubblePolicy.shouldShowBubble(
                enabled = true,
                mode = FloatingBubbleVisibilityMode.ALWAYS_ON,
                sessionState = SessionConnectionState.IDLE,
                vpnState = VpnBridgeState.IDLE,
                canDrawOverlays = true,
            ),
        )
        assertFalse(
            FloatingBubblePolicy.shouldShowBubble(
                enabled = false,
                mode = FloatingBubbleVisibilityMode.ALWAYS_ON,
                sessionState = SessionConnectionState.CONNECTED,
                vpnState = VpnBridgeState.ACTIVE,
                canDrawOverlays = true,
            ),
        )
        assertFalse(
            FloatingBubblePolicy.shouldShowBubble(
                enabled = true,
                mode = FloatingBubbleVisibilityMode.ALWAYS_ON,
                sessionState = SessionConnectionState.CONNECTED,
                vpnState = VpnBridgeState.ACTIVE,
                canDrawOverlays = false,
            ),
        )

        // Disconnected placeholder formatting
        assertTrue(FloatingBubblePolicy.isDisconnectedPlaceholder(SessionConnectionState.IDLE))
        assertFalse(FloatingBubblePolicy.isDisconnectedPlaceholder(SessionConnectionState.CONNECTED))
        assertEquals("--" to "--", FloatingBubblePolicy.formatBubbleLines(null, SessionConnectionState.IDLE))
        assertEquals("--", FloatingBubblePolicy.formatShortNumber(-55, SessionConnectionState.IDLE))

        // Size clamping
        assertEquals(40, FloatingBubblePolicy.clampSizeDp(20))
        assertEquals(64, FloatingBubblePolicy.clampSizeDp(64))
        assertEquals(120, FloatingBubblePolicy.clampSizeDp(200))

        // Built-in extensible icon styles
        val expectedStyleIds = listOf("bars", "arc_gauge", "wifi_fill", "dot_number", "number_only")
        assertEquals(expectedStyleIds, FloatingBubbleStyle.ALL_STYLES.map { it.id })
        assertEquals(5, FloatingBubbleStyle.ALL_STYLES.map { it.id }.toSet().size)

        // 3 dB hysteresis remains intact
        assertEquals(
            BackgroundPersistencePolicy.SignalQualityTier.GOOD,
            BackgroundPersistencePolicy.classifySignalTier(
                rssiDbm = -66,
                state = SessionConnectionState.CONNECTED,
                previousTier = BackgroundPersistencePolicy.SignalQualityTier.GOOD,
            ),
        )

        // SharedPreferences persistence round-trip
        val context = ApplicationProvider.getApplicationContext<Context>()
        BackgroundPersistencePrefs.setFloatingBubbleSizeDp(context, 92)
        BackgroundPersistencePrefs.setFloatingBubbleStyle(context, FloatingBubbleStyle.ARC_GAUGE)
        BackgroundPersistencePrefs.setFloatingBubbleVisibilityMode(context, FloatingBubbleVisibilityMode.ALWAYS_ON)

        assertEquals(92, BackgroundPersistencePrefs.getFloatingBubbleSizeDp(context))
        assertEquals(FloatingBubbleStyle.ARC_GAUGE, BackgroundPersistencePrefs.getFloatingBubbleStyle(context))
        assertEquals(
            FloatingBubbleVisibilityMode.ALWAYS_ON,
            BackgroundPersistencePrefs.getFloatingBubbleVisibilityMode(context),
        )
    }

    @Test
    fun `one tap ready step ordering and session reuse policy match canonical sequence`() {
        val expectedIds = listOf(
            "mode_switch",
            "usb_perm",
            "mcu_probe",
            "fw_upload",
            "eeprom",
            "mcu_test",
            "mac_init",
            "bbp_wcid",
            "bbp_init",
            "rf_init",
            "cal",
            "rxdc",
        )
        assertEquals(expectedIds, OneTapReadyPolicy.ORDERED_STEPS.map { it.id })
        assertEquals(expectedIds, OneTapReadyPolicy.initialOverlaySteps().map { it.id })
        assertEquals(11, OneTapReadyPolicy.ORDERED_STEPS.last().stepNumber)
        assertNotNull(OneTapReadyPolicy.ORDERED_STEPS.firstOrNull { it.id == "mode_switch" && it.stepNumber == 1 })

        // First run requires init
        assertTrue(
            OneTapReadyPolicy.shouldRunInit(
                adapterInitializedThisSession = false,
                initializedDeviceName = null,
                currentDeviceName = "/dev/bus/usb/001/002",
                hasFirmwareRunning = false,
                hasRxdcCalResult = false,
            ),
        )
        // Same session + same device + ready state skips repeat init
        assertFalse(
            OneTapReadyPolicy.shouldRunInit(
                adapterInitializedThisSession = true,
                initializedDeviceName = "/dev/bus/usb/001/002",
                currentDeviceName = "/dev/bus/usb/001/002",
                hasFirmwareRunning = true,
                hasRxdcCalResult = true,
            ),
        )
        // Replugged dongle (different USB device name) triggers init again
        assertTrue(
            OneTapReadyPolicy.shouldRunInit(
                adapterInitializedThisSession = true,
                initializedDeviceName = "/dev/bus/usb/001/002",
                currentDeviceName = "/dev/bus/usb/001/003",
                hasFirmwareRunning = true,
                hasRxdcCalResult = true,
            ),
        )
        // Missing device name forces init check
        assertTrue(
            OneTapReadyPolicy.shouldRunInit(
                adapterInitializedThisSession = true,
                initializedDeviceName = "/dev/bus/usb/001/002",
                currentDeviceName = null,
                hasFirmwareRunning = true,
                hasRxdcCalResult = true,
            ),
        )
    }

    private fun createMinimalValidApkZip(target: File): File {
        ZipOutputStream(target.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(byteArrayOf(0x03, 0x00, 0x08, 0x00))
            zos.closeEntry()
        }
        return target
    }

    private fun createApkZipWithSigningBlock(file: File, schemeId: Int, certBytes: ByteArray): File {
        val rawZip = createMinimalValidApkZip(tempFolder.newFile("base_${file.name}")).readBytes()
        // Locate End of Central Directory (EOCD)
        var eocdOffset = -1
        for (i in rawZip.size - 22 downTo 0) {
            if (rawZip[i] == 0x50.toByte() && rawZip[i + 1] == 0x4B.toByte() &&
                rawZip[i + 2] == 0x05.toByte() && rawZip[i + 3] == 0x06.toByte()
            ) {
                eocdOffset = i
                break
            }
        }
        val buf = ByteBuffer.wrap(rawZip).order(ByteOrder.LITTLE_ENDIAN)
        val cdOffset = buf.getInt(eocdOffset + 16)

        // Build minimal v2/v3 signing scheme value: signers[signer[signedData[digests[], certs[cert]]]]
        val certSeq = lengthPrefixed(lengthPrefixed(certBytes))
        val digestsSeq = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(0).array()
        val signedData = lengthPrefixed(digestsSeq + certSeq)
        val signer = lengthPrefixed(signedData)
        val schemeValue = lengthPrefixed(signer)

        // Pair: uint64(4 + value.size) + uint32(id) + value
        val pairLen = 4L + schemeValue.size.toLong()
        val pairBytes = ByteBuffer.allocate(8 + 4 + schemeValue.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(pairLen)
            putInt(schemeId)
            put(schemeValue)
        }.array()

        // APK Signing Block: uint64(size) + pairs + uint64(size) + magic(16)
        val blockSizeField = pairBytes.size.toLong() + 8L + 16L
        val sigBlock = ByteBuffer.allocate(8 + pairBytes.size + 8 + 16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putLong(blockSizeField)
            put(pairBytes)
            putLong(blockSizeField)
            putLong(0x20676953204b5041L) // "APK Sig "
            putLong(0x3234206b636f6c42L) // "Block 42"
        }.array()

        // Update EOCD central directory offset to account for inserted signing block
        val patchedTail = rawZip.copyOfRange(cdOffset, rawZip.size)
        val tailBuf = ByteBuffer.wrap(patchedTail).order(ByteOrder.LITTLE_ENDIAN)
        val newCdOffset = cdOffset + sigBlock.size
        tailBuf.putInt((eocdOffset - cdOffset) + 16, newCdOffset)

        val out = ByteArrayOutputStream()
        out.write(rawZip, 0, cdOffset)
        out.write(sigBlock)
        out.write(patchedTail)
        file.writeBytes(out.toByteArray())
        return file
    }

    private fun lengthPrefixed(data: ByteArray): ByteArray =
        ByteBuffer.allocate(4 + data.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(data.size)
            .put(data)
            .array()
}
