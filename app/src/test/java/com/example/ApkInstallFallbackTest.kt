package com.example

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.test.core.app.ApplicationProvider
import com.example.update.ApkUpdateInstaller
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ApkInstallFallbackTest {

    @Test
    fun selectsSystemInstallerFallbackForBlockedAndInternalErrorsOnlyWhenApkExists() {
        assertTrue(
            ApkUpdateInstaller.shouldLaunchSystemInstallerFallback(
                status = PackageInstaller.STATUS_FAILURE,
                statusMessage = "INSTALL_FAILED_INTERNAL_ERROR: Permission Denied",
                hasVerifiedApkFile = true,
            ),
        )
        assertTrue(
            ApkUpdateInstaller.shouldLaunchSystemInstallerFallback(
                status = PackageInstaller.STATUS_FAILURE_BLOCKED,
                statusMessage = "Blocked by MIUI",
                hasVerifiedApkFile = true,
            ),
        )
        assertFalse(
            ApkUpdateInstaller.shouldLaunchSystemInstallerFallback(
                status = PackageInstaller.STATUS_FAILURE,
                statusMessage = "INSTALL_FAILED_INTERNAL_ERROR: Permission Denied",
                hasVerifiedApkFile = false,
            ),
        )
        assertFalse(
            ApkUpdateInstaller.shouldLaunchSystemInstallerFallback(
                status = PackageInstaller.STATUS_FAILURE_ABORTED,
                statusMessage = "Cancelled",
                hasVerifiedApkFile = true,
            ),
        )
        assertFalse(
            ApkUpdateInstaller.shouldLaunchSystemInstallerFallback(
                status = PackageInstaller.STATUS_FAILURE_CONFLICT,
                statusMessage = "INSTALL_FAILED_UPDATE_INCOMPATIBLE",
                hasVerifiedApkFile = true,
            ),
        )
        assertFalse(
            ApkUpdateInstaller.shouldLaunchSystemInstallerFallback(
                status = PackageInstaller.STATUS_FAILURE_STORAGE,
                statusMessage = "Not enough storage",
                hasVerifiedApkFile = true,
            ),
        )
        assertFalse(
            ApkUpdateInstaller.shouldLaunchSystemInstallerFallback(
                status = PackageInstaller.STATUS_SUCCESS,
                statusMessage = null,
                hasVerifiedApkFile = true,
            ),
        )
        assertFalse(
            ApkUpdateInstaller.shouldLaunchSystemInstallerFallback(
                status = PackageInstaller.STATUS_PENDING_USER_ACTION,
                statusMessage = null,
                hasVerifiedApkFile = true,
            ),
        )
    }

    @Test
    fun buildSystemInstallerIntentUsesFileProviderContentUriAndArchiveMime() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val updatesDir = File(context.cacheDir, "apk_updates").apply { mkdirs() }
        val apkFile = File(updatesDir, "test-update.apk").apply {
            writeBytes(byteArrayOf(0x50, 0x4B, 0x03, 0x04))
        }
        try {
            val intent = ApkUpdateInstaller.buildSystemInstallerIntent(context, apkFile)
            assertEquals(Intent.ACTION_VIEW, intent.action)
            assertEquals("application/vnd.android.package-archive", intent.type)
            assertNotNull(intent.data)
            assertEquals("content", intent.data?.scheme)
            assertTrue((intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)
            assertTrue((intent.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0)
        } finally {
            apkFile.delete()
        }
    }
}
