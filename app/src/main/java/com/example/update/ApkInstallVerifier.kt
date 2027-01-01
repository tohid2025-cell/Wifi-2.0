package com.example.update

import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import android.os.StatFs
import androidx.core.content.pm.PackageInfoCompat
import com.example.usb.CauseLikelihood
import com.example.usb.DiagnosedCause
import com.example.usb.FailureDiagnosticsReport
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipFile

data class PreInstallCheckItem(
    val id: String,
    val label: String,
    val passed: Boolean,
    val detail: String,
)

data class ParsedApkMetadata(
    val packageName: String?,
    val versionCode: Long?,
    val versionName: String?,
    val signingCertSha256: Set<String>,
)

data class PreInstallVerificationResult(
    val passed: Boolean,
    val checks: List<PreInstallCheckItem>,
    val firstFailureMessage: String?,
    val failingCheckId: String? = null,
    val canRequestPackageInstalls: Boolean = true,
    val signingKeyMismatch: Boolean = false,
    val installedCertSha256: Set<String> = emptySet(),
    val downloadedCertSha256: Set<String> = emptySet(),
    val actualSizeBytes: Long = 0L,
    val expectedSizeBytes: Long = 0L,
    val actualApkSha256: String? = null,
    val expectedApkSha256: String? = null,
    val installedVersionCode: Long = 0L,
    val downloadedVersionCode: Long? = null,
    val availableStorageBytes: Long? = null,
    val requiredStorageBytes: Long = 0L,
    val certUnreadableWarning: Boolean = false,
    val warningMessage: String? = null,
)

data class ApkZipValidationResult(
    val valid: Boolean,
    val hasZipMagic: Boolean,
    val hasAndroidManifest: Boolean,
    val reason: String,
)

data class SignatureComparisonResult(
    val matches: Boolean,
    val mismatchDetected: Boolean,
    val installedFingerprints: Set<String>,
    val downloadedFingerprints: Set<String>,
    val message: String,
)

object ApkInstallVerifier {

    const val DIFFERENT_SIGNING_KEY_MESSAGE =
        "Signed with a different key. Uninstall once, then install; later updates work in-app"
    const val INCOMPLETE_DOWNLOAD_MESSAGE =
        "Download incomplete, try again"
    const val CERT_UNREADABLE_WARNING_MESSAGE =
        "Could not verify the signature, Android will verify it during install"
    // Matches app/release.keystore.sha256 for fallback verification when PackageManager omits installed signer info.
    const val KNOWN_RELEASE_CERT_SHA256 =
        "FA:3E:80:DF:63:92:93:15:CF:44:82:D1:41:7E:5B:04:88:0E:66:31:19:1C:30:DB:DD:A3:C9:11:9B:15:55:34"

    private const val APK_SIG_BLOCK_MAGIC_LO = 0x20676953204b5041L // "APK Sig "
    private const val APK_SIG_BLOCK_MAGIC_HI = 0x3234206b636f6c42L // "Block 42"
    private const val APK_SIGNATURE_SCHEME_V2_BLOCK_ID = 0x7109871a
    private const val APK_SIGNATURE_SCHEME_V3_BLOCK_ID = 0xf05368c0.toInt()
    private const val ZIP_EOCD_SIGNATURE = 0x06054b50
    private const val ZIP_EOCD_MIN_SIZE = 22
    private const val ZIP_EOCD_MAX_COMMENT = 65535

    fun normalizeSha256Hex(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
            .removePrefix("sha256:")
            .removePrefix("SHA256:")
            .replace(":", "")
            .replace(" ", "")
            .lowercase(Locale.US)
        return cleaned.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }
    }

    fun formatColonFingerprint(hex64OrRaw: String): String {
        val hex = hex64OrRaw.replace(":", "").replace(" ", "").uppercase(Locale.US)
        if (hex.length != 64) return hex
        return hex.chunked(2).joinToString(":")
    }

    fun computeFileSha256Hex(file: File): String? {
        if (!file.isFile) return null
        return runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(16 * 1024)
            FileInputStream(file).use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            md.digest().joinToString("") { "%02x".format(Locale.US, it) }
        }.getOrNull()
    }

    fun sha256CertFingerprint(certBytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(certBytes)
        return digest.joinToString(":") { "%02X".format(Locale.US, it) }
    }

    fun compareSigningCertificates(
        installedCertsRaw: Set<String>,
        downloadedCertsRaw: Set<String>,
    ): SignatureComparisonResult {
        val installedNorm = installedCertsRaw.mapNotNull { normalizeSha256Hex(it) }.map { formatColonFingerprint(it) }.toSet()
        val downloadedNorm = downloadedCertsRaw.mapNotNull { normalizeSha256Hex(it) }.map { formatColonFingerprint(it) }.toSet()

        if (downloadedNorm.isEmpty()) {
            return SignatureComparisonResult(
                matches = false,
                mismatchDetected = false,
                installedFingerprints = installedNorm,
                downloadedFingerprints = emptySet(),
                message = CERT_UNREADABLE_WARNING_MESSAGE,
            )
        }
        if (installedNorm.isEmpty()) {
            // Fall back to known release certificate fingerprint when PackageManager omits installed signer info.
            val knownNorm = formatColonFingerprint(KNOWN_RELEASE_CERT_SHA256)
            return if (downloadedNorm.contains(knownNorm)) {
                SignatureComparisonResult(
                    matches = true,
                    mismatchDetected = false,
                    installedFingerprints = emptySet(),
                    downloadedFingerprints = downloadedNorm,
                    message = "Signing certificate matches known release key ($knownNorm).",
                )
            } else {
                SignatureComparisonResult(
                    matches = false,
                    mismatchDetected = false,
                    installedFingerprints = emptySet(),
                    downloadedFingerprints = downloadedNorm,
                    message = CERT_UNREADABLE_WARNING_MESSAGE,
                )
            }
        }
        val overlap = installedNorm.intersect(downloadedNorm)
        return if (overlap.isNotEmpty()) {
            SignatureComparisonResult(
                matches = true,
                mismatchDetected = false,
                installedFingerprints = installedNorm,
                downloadedFingerprints = downloadedNorm,
                message = "Signing certificate matches (${overlap.first()}).",
            )
        } else {
            SignatureComparisonResult(
                matches = false,
                mismatchDetected = true,
                installedFingerprints = installedNorm,
                downloadedFingerprints = downloadedNorm,
                message = DIFFERENT_SIGNING_KEY_MESSAGE,
            )
        }
    }

    fun hasZipMagicHeader(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        return runCatching {
            val header = ByteArray(4)
            FileInputStream(file).use { input ->
                var total = 0
                while (total < 4) {
                    val r = input.read(header, total, 4 - total)
                    if (r <= 0) break
                    total += r
                }
                total == 4 &&
                    header[0] == 0x50.toByte() && // 'P'
                    header[1] == 0x4B.toByte() && // 'K'
                    header[2] == 0x03.toByte() &&
                    header[3] == 0x04.toByte()
            }
        }.getOrDefault(false)
    }

    fun isValidZipApk(file: File): ApkZipValidationResult {
        if (!file.isFile || file.length() <= 0L) {
            return ApkZipValidationResult(
                valid = false,
                hasZipMagic = false,
                hasAndroidManifest = false,
                reason = "$INCOMPLETE_DOWNLOAD_MESSAGE (file missing or empty)",
            )
        }
        val magicOk = hasZipMagicHeader(file)
        if (!magicOk) {
            return ApkZipValidationResult(
                valid = false,
                hasZipMagic = false,
                hasAndroidManifest = false,
                reason = "$INCOMPLETE_DOWNLOAD_MESSAGE (not a valid APK/ZIP header)",
            )
        }
        return runCatching {
            ZipFile(file).use { zip ->
                val hasManifest = zip.getEntry("AndroidManifest.xml") != null
                if (!hasManifest) {
                    ApkZipValidationResult(
                        valid = false,
                        hasZipMagic = true,
                        hasAndroidManifest = false,
                        reason = "$INCOMPLETE_DOWNLOAD_MESSAGE (missing AndroidManifest.xml)",
                    )
                } else {
                    ApkZipValidationResult(
                        valid = true,
                        hasZipMagic = true,
                        hasAndroidManifest = true,
                        reason = "Valid APK ZIP archive with AndroidManifest.xml",
                    )
                }
            }
        }.getOrElse { err ->
            ApkZipValidationResult(
                valid = false,
                hasZipMagic = true,
                hasAndroidManifest = false,
                reason = "$INCOMPLETE_DOWNLOAD_MESSAGE (${err.message ?: err::class.java.simpleName})",
            )
        }
    }

    /**
     * Pure-JVM fallback selector for signing certificate byte arrays:
     * prefers apkContentsSigners -> signingCertificateHistory -> legacy signatures.
     */
    fun selectSignerByteArrays(
        apkContentsSigners: List<ByteArray>?,
        signingCertificateHistory: List<ByteArray>?,
        legacySignatures: List<ByteArray>?,
    ): List<ByteArray> {
        val fromContents = apkContentsSigners?.filter { it.isNotEmpty() }.orEmpty()
        if (fromContents.isNotEmpty()) return fromContents
        val fromHistory = signingCertificateHistory?.filter { it.isNotEmpty() }.orEmpty()
        if (fromHistory.isNotEmpty()) return fromHistory
        return legacySignatures?.filter { it.isNotEmpty() }.orEmpty()
    }

    @Suppress("DEPRECATION")
    fun extractSignaturesFromPackageInfo(pkgInfo: PackageInfo?): Set<String> {
        if (pkgInfo == null) return emptySet()
        val api28Contents: List<ByteArray>?
        val api28History: List<ByteArray>?
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signingInfo = pkgInfo.signingInfo
            api28Contents = signingInfo?.apkContentsSigners?.map { it.toByteArray() }
            api28History = signingInfo?.signingCertificateHistory?.map { it.toByteArray() }
        } else {
            api28Contents = null
            api28History = null
        }
        val legacy = pkgInfo.signatures?.map { it.toByteArray() }
        val chosen = selectSignerByteArrays(api28Contents, api28History, legacy)
        return chosen.map { sha256CertFingerprint(it) }.toSet()
    }

    @Suppress("DEPRECATION")
    fun readInstalledSigningCerts(context: Context): Set<String> {
        val pm = context.packageManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = runCatching {
                pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            }.getOrNull()
            val modern = extractSignaturesFromPackageInfo(info)
            if (modern.isNotEmpty()) return modern
        }
        val legacyInfo = runCatching {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        }.getOrNull()
        val legacy = extractSignaturesFromPackageInfo(legacyInfo)
        if (legacy.isNotEmpty()) return legacy

        // Fallback: parse v2/v3 APK Signing Block directly from the installed base APK.
        val sourceApk = context.applicationInfo?.sourceDir?.let(::File)
        if (sourceApk != null && sourceApk.isFile) {
            val fromBlock = readSigningCertsFromApkSigningBlock(sourceApk)
            if (fromBlock.isNotEmpty()) return fromBlock
        }
        return emptySet()
    }

    /**
     * Parses the Android APK Signing Block (v2 scheme 0x7109871a / v3 scheme 0xf05368c0) directly
     * from the ZIP file to extract SHA-256 fingerprints of signer X.509 certificates when
     * PackageManager.getPackageArchiveInfo omits signingInfo on OEM ROMs (MIUI/HyperOS).
     */
    fun readSigningCertsFromApkSigningBlock(apkFile: File): Set<String> {
        if (!apkFile.isFile || apkFile.length() < ZIP_EOCD_MIN_SIZE.toLong()) return emptySet()
        return runCatching {
            RandomAccessFile(apkFile, "r").use { raf ->
                val fileLen = raf.length()
                val maxSearch = minOf(fileLen, (ZIP_EOCD_MIN_SIZE + ZIP_EOCD_MAX_COMMENT).toLong()).toInt()
                val tailStart = fileLen - maxSearch
                val tail = ByteArray(maxSearch)
                raf.seek(tailStart)
                raf.readFully(tail)
                val tailBuf = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)

                var eocdOffsetInTail = -1
                for (i in maxSearch - ZIP_EOCD_MIN_SIZE downTo 0) {
                    if (tailBuf.getInt(i) == ZIP_EOCD_SIGNATURE) {
                        val commentLen = tailBuf.getShort(i + 20).toInt() and 0xFFFF
                        if (i + ZIP_EOCD_MIN_SIZE + commentLen == maxSearch) {
                            eocdOffsetInTail = i
                            break
                        }
                    }
                }
                if (eocdOffsetInTail < 0) return@use emptySet()

                val cdOffset = tailBuf.getInt(eocdOffsetInTail + 16).toLong() and 0xFFFFFFFFL
                if (cdOffset < 32L || cdOffset > fileLen) return@use emptySet()

                val footer = ByteArray(24)
                raf.seek(cdOffset - 24L)
                raf.readFully(footer)
                val footerBuf = ByteBuffer.wrap(footer).order(ByteOrder.LITTLE_ENDIAN)
                val blockSizeFooter = footerBuf.getLong(0)
                val magicLo = footerBuf.getLong(8)
                val magicHi = footerBuf.getLong(16)
                if (magicLo != APK_SIG_BLOCK_MAGIC_LO || magicHi != APK_SIG_BLOCK_MAGIC_HI) {
                    return@use emptySet()
                }
                if (blockSizeFooter < 24L || blockSizeFooter > cdOffset - 8L) return@use emptySet()

                val blockStart = cdOffset - blockSizeFooter - 8L
                val totalLen = (blockSizeFooter + 8L)
                if (totalLen > 16L * 1024L * 1024L) return@use emptySet()

                val blockBytes = ByteArray(totalLen.toInt())
                raf.seek(blockStart)
                raf.readFully(blockBytes)
                val blockBuf = ByteBuffer.wrap(blockBytes).order(ByteOrder.LITTLE_ENDIAN)
                val blockSizeHeader = blockBuf.getLong(0)
                if (blockSizeHeader != blockSizeFooter) return@use emptySet()

                val endPairs = blockBytes.size - 24
                var pos = 8
                val v3Certs = linkedSetOf<String>()
                val v2Certs = linkedSetOf<String>()

                while (pos + 12 <= endPairs) {
                    val pairLen = blockBuf.getLong(pos)
                    pos += 8
                    if (pairLen < 4L || pos + pairLen > endPairs) break
                    val id = blockBuf.getInt(pos)
                    val valueStart = pos + 4
                    val valueLen = (pairLen - 4L).toInt()
                    if (id == APK_SIGNATURE_SCHEME_V3_BLOCK_ID || id == APK_SIGNATURE_SCHEME_V2_BLOCK_ID) {
                        val target = if (id == APK_SIGNATURE_SCHEME_V3_BLOCK_ID) v3Certs else v2Certs
                        extractCertsFromSchemeBlock(blockBytes, valueStart, valueLen, target)
                    }
                    pos += pairLen.toInt()
                }
                if (v3Certs.isNotEmpty()) v3Certs else v2Certs
            }
        }.getOrDefault(emptySet())
    }

    private fun extractCertsFromSchemeBlock(
        src: ByteArray,
        offset: Int,
        length: Int,
        out: MutableSet<String>,
    ) {
        if (length < 4 || offset < 0 || offset + length > src.size) return
        val buf = ByteBuffer.wrap(src, offset, length).order(ByteOrder.LITTLE_ENDIAN)
        val signersLen = buf.int
        if (signersLen <= 0 || signersLen > buf.remaining()) return
        val signersEnd = buf.position() + signersLen
        while (buf.position() + 4 <= signersEnd) {
            val signerLen = buf.int
            if (signerLen <= 0 || signerLen > signersEnd - buf.position()) break
            val signerEnd = buf.position() + signerLen
            // First length-prefixed field in signer is signedData
            if (buf.position() + 4 > signerEnd) break
            val signedDataLen = buf.int
            if (signedDataLen <= 0 || signedDataLen > signerEnd - buf.position()) {
                buf.position(signerEnd)
                continue
            }
            val signedDataEnd = buf.position() + signedDataLen
            // Inside signedData: 1) digests (skip), 2) certificates
            if (buf.position() + 4 > signedDataEnd) {
                buf.position(signerEnd)
                continue
            }
            val digestsLen = buf.int
            if (digestsLen < 0 || digestsLen > signedDataEnd - buf.position()) {
                buf.position(signerEnd)
                continue
            }
            buf.position(buf.position() + digestsLen)
            if (buf.position() + 4 > signedDataEnd) {
                buf.position(signerEnd)
                continue
            }
            val certsLen = buf.int
            if (certsLen <= 0 || certsLen > signedDataEnd - buf.position()) {
                buf.position(signerEnd)
                continue
            }
            val certsEnd = buf.position() + certsLen
            while (buf.position() + 4 <= certsEnd) {
                val certLen = buf.int
                if (certLen <= 0 || certLen > certsEnd - buf.position()) break
                val certBytes = ByteArray(certLen)
                buf.get(certBytes)
                out += sha256CertFingerprint(certBytes)
            }
            buf.position(signerEnd)
        }
    }

    @Suppress("DEPRECATION")
    fun readApkArchiveMetadata(context: Context, apkFile: File): ParsedApkMetadata? {
        if (!apkFile.isFile) return null
        val pm = context.packageManager
        val absPath = apkFile.absolutePath
        val primaryFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES or PackageManager.GET_META_DATA
        } else {
            PackageManager.GET_SIGNATURES or PackageManager.GET_META_DATA
        }
        val archiveInfo = runCatching {
            pm.getPackageArchiveInfo(absPath, primaryFlags)
        }.getOrNull()

        archiveInfo?.applicationInfo?.let { appInfo ->
            appInfo.sourceDir = absPath
            appInfo.publicSourceDir = absPath
        }

        var certs = extractSignaturesFromPackageInfo(archiveInfo)

        // Fallback on Xiaomi/MIUI & quirky OEM ROMs where GET_SIGNING_CERTIFICATES returns empty
        val legacyArchiveInfo = if (archiveInfo == null || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && certs.isEmpty())) {
            runCatching {
                pm.getPackageArchiveInfo(absPath, PackageManager.GET_SIGNATURES or PackageManager.GET_META_DATA)
            }.getOrNull()?.also { info ->
                info.applicationInfo?.let { appInfo ->
                    appInfo.sourceDir = absPath
                    appInfo.publicSourceDir = absPath
                }
            }
        } else {
            null
        }
        if (certs.isEmpty() && legacyArchiveInfo != null) {
            certs = extractSignaturesFromPackageInfo(legacyArchiveInfo)
        }

        // Fallback: parse v2/v3 APK Signing Block directly if PackageManager still returned no certificates.
        if (certs.isEmpty()) {
            certs = readSigningCertsFromApkSigningBlock(apkFile)
        }

        val resolvedInfo = archiveInfo ?: legacyArchiveInfo
        if (resolvedInfo == null) {
            return if (certs.isNotEmpty()) {
                ParsedApkMetadata(
                    packageName = null,
                    versionCode = null,
                    versionName = null,
                    signingCertSha256 = certs,
                )
            } else {
                null
            }
        }
        val vCode = PackageInfoCompat.getLongVersionCode(resolvedInfo)
        return ParsedApkMetadata(
            packageName = resolvedInfo.packageName,
            versionCode = vCode,
            versionName = resolvedInfo.versionName,
            signingCertSha256 = certs,
        )
    }

    fun readAvailableInternalStorageBytes(context: Context): Long? {
        return runCatching {
            StatFs(context.filesDir.absolutePath).availableBytes
        }.getOrNull()
    }

    fun verifyPreInstall(
        context: Context,
        apkFile: File,
        expectedAssetSizeBytes: Long,
        expectedSha256: String?,
        installedPackageName: String = context.packageName,
        installedVersionCode: Long,
        installedCerts: Set<String> = readInstalledSigningCerts(context),
        archiveMetadata: ParsedApkMetadata? = readApkArchiveMetadata(context, apkFile),
        availableStorageBytes: Long? = readAvailableInternalStorageBytes(context),
        canRequestPackageInstalls: Boolean = ApkUpdateInstaller.canRequestPackageInstalls(context),
    ): PreInstallVerificationResult {
        val checks = mutableListOf<PreInstallCheckItem>()
        val actualSize = if (apkFile.isFile) apkFile.length() else 0L

        // 1. Unknown-sources permission (checked first, surfaced ONLY when literally false)
        checks += PreInstallCheckItem(
            id = "unknown_sources",
            label = "Install unknown apps permission",
            passed = canRequestPackageInstalls,
            detail = if (canRequestPackageInstalls) {
                "Permission granted (canRequestPackageInstalls=true)"
            } else {
                "Permission denied (canRequestPackageInstalls=false)"
            },
        )

        // 2. Downloaded file size == published release asset size
        val sizePassed = apkFile.isFile && actualSize > 0L &&
            (expectedAssetSizeBytes <= 0L || actualSize == expectedAssetSizeBytes)
        val sizeDetail = when {
            !apkFile.isFile -> "$INCOMPLETE_DOWNLOAD_MESSAGE (file missing on disk)"
            actualSize <= 0L -> "$INCOMPLETE_DOWNLOAD_MESSAGE (0 bytes)"
            expectedAssetSizeBytes > 0L && actualSize != expectedAssetSizeBytes ->
                "$INCOMPLETE_DOWNLOAD_MESSAGE (got $actualSize B, expected $expectedAssetSizeBytes B)"
            expectedAssetSizeBytes > 0L -> "Matched published asset size ($actualSize B)"
            else -> "Downloaded APK size: $actualSize B"
        }
        checks += PreInstallCheckItem(
            id = "file_size",
            label = "Downloaded file size",
            passed = sizePassed,
            detail = sizeDetail,
        )

        // 2b. Valid ZIP/APK container with AndroidManifest.xml (rejects HTML / partial files)
        val zipCheck = isValidZipApk(apkFile)
        checks += PreInstallCheckItem(
            id = "apk_zip",
            label = "APK archive integrity",
            passed = zipCheck.valid,
            detail = zipCheck.reason,
        )

        // 3. Published SHA-256 checksum (if published on release)
        val normalizedExpectedSha = normalizeSha256Hex(expectedSha256)
        val actualSha = computeFileSha256Hex(apkFile)
        val shaPassed = normalizedExpectedSha == null || (actualSha != null && actualSha == normalizedExpectedSha)
        val shaDetail = when {
            normalizedExpectedSha == null -> "No SHA-256 published with release (skipped)"
            actualSha == null -> "$INCOMPLETE_DOWNLOAD_MESSAGE (could not hash APK)"
            actualSha == normalizedExpectedSha -> "SHA-256 matched (${actualSha.take(12)}...)"
            else -> "$INCOMPLETE_DOWNLOAD_MESSAGE (SHA-256 mismatch)"
        }
        checks += PreInstallCheckItem(
            id = "sha256",
            label = "Published SHA-256 checksum",
            passed = shaPassed,
            detail = shaDetail,
        )

        // 4. Signing certificate comparison (installed vs downloaded APK)
        // If certificate cannot be read locally (e.g. Xiaomi/MIUI PackageManager quirk),
        // do NOT block install — record a clear warning and let Android PackageInstaller verify.
        val certCompare = compareSigningCertificates(
            installedCertsRaw = installedCerts,
            downloadedCertsRaw = archiveMetadata?.signingCertSha256.orEmpty(),
        )
        val packageIdMismatch = archiveMetadata?.packageName != null &&
            archiveMetadata.packageName != installedPackageName
        val certUnreadable = archiveMetadata == null ||
            certCompare.downloadedFingerprints.isEmpty() ||
            (certCompare.installedFingerprints.isEmpty() && !certCompare.matches)
        val certPassed = !packageIdMismatch && !certCompare.mismatchDetected
        val certWarning = if (certPassed && certUnreadable) CERT_UNREADABLE_WARNING_MESSAGE else null
        val certDetail = when {
            packageIdMismatch ->
                "Package ID conflict: APK is ${archiveMetadata?.packageName}, installed is $installedPackageName"
            certCompare.mismatchDetected -> certCompare.message
            certUnreadable -> CERT_UNREADABLE_WARNING_MESSAGE
            else -> certCompare.message
        }
        checks += PreInstallCheckItem(
            id = "signing_cert",
            label = "Signing key verification",
            passed = certPassed,
            detail = certDetail,
        )

        // 5. Version code strictly higher than installed
        // If archive metadata couldn't be parsed at all on a valid ZIP, let Android decide with warning.
        val dlCode = archiveMetadata?.versionCode
        val versionPassed = if (dlCode == null && zipCheck.valid) {
            true
        } else {
            dlCode != null && dlCode > installedVersionCode
        }
        val versionDetail = when {
            dlCode == null && zipCheck.valid ->
                "Could not read APK versionCode locally; Android will verify during install."
            dlCode == null -> "Could not read downloaded APK versionCode"
            dlCode <= installedVersionCode ->
                "Version check failed: downloaded versionCode ($dlCode) <= installed ($installedVersionCode)"
            else -> "Downloaded versionCode ($dlCode) > installed ($installedVersionCode)"
        }
        checks += PreInstallCheckItem(
            id = "version_code",
            label = "Version code check",
            passed = versionPassed,
            detail = versionDetail,
        )

        // 6. Free storage check (needs >= max(2 * apkSize + 16 MB, 32 MB))
        val requiredBytes = maxOf(actualSize * 2L + 16L * 1024L * 1024L, 32L * 1024L * 1024L)
        val storagePassed = availableStorageBytes == null || availableStorageBytes >= requiredBytes
        val storageDetail = if (availableStorageBytes == null) {
            "Storage check skipped (unavailable)"
        } else if (storagePassed) {
            "Free storage: ${formatMb(availableStorageBytes)} (need ~${formatMb(requiredBytes)})"
        } else {
            "Insufficient free storage: ${formatMb(availableStorageBytes)} available, need ~${formatMb(requiredBytes)}"
        }
        checks += PreInstallCheckItem(
            id = "free_storage",
            label = "Free storage space",
            passed = storagePassed,
            detail = storageDetail,
        )

        val firstFailed = checks.firstOrNull { !it.passed }
        return PreInstallVerificationResult(
            passed = firstFailed == null,
            checks = checks,
            firstFailureMessage = firstFailed?.detail,
            failingCheckId = firstFailed?.id,
            canRequestPackageInstalls = canRequestPackageInstalls,
            signingKeyMismatch = certCompare.mismatchDetected,
            installedCertSha256 = certCompare.installedFingerprints,
            downloadedCertSha256 = certCompare.downloadedFingerprints,
            actualSizeBytes = actualSize,
            expectedSizeBytes = expectedAssetSizeBytes,
            actualApkSha256 = actualSha,
            expectedApkSha256 = normalizedExpectedSha,
            installedVersionCode = installedVersionCode,
            downloadedVersionCode = dlCode,
            availableStorageBytes = availableStorageBytes,
            requiredStorageBytes = requiredBytes,
            certUnreadableWarning = certUnreadable && firstFailed == null,
            warningMessage = certWarning,
        )
    }

    private fun formatMb(bytes: Long): String =
        String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
}

object ApkInstallDiagnostics {

    fun parsePackageInstallerStatusName(status: Int): String = when (status) {
        PackageInstaller.STATUS_SUCCESS -> "STATUS_SUCCESS"
        PackageInstaller.STATUS_PENDING_USER_ACTION -> "STATUS_PENDING_USER_ACTION"
        PackageInstaller.STATUS_FAILURE -> "STATUS_FAILURE"
        PackageInstaller.STATUS_FAILURE_BLOCKED -> "STATUS_FAILURE_BLOCKED"
        PackageInstaller.STATUS_FAILURE_ABORTED -> "STATUS_FAILURE_ABORTED"
        PackageInstaller.STATUS_FAILURE_INVALID -> "STATUS_FAILURE_INVALID"
        PackageInstaller.STATUS_FAILURE_CONFLICT -> "STATUS_FAILURE_CONFLICT"
        PackageInstaller.STATUS_FAILURE_STORAGE -> "STATUS_FAILURE_STORAGE"
        PackageInstaller.STATUS_FAILURE_INCOMPATIBLE -> "STATUS_FAILURE_INCOMPATIBLE"
        else -> "STATUS_UNKNOWN($status)"
    }

    fun analyzeInstallFailure(
        preCheck: PreInstallVerificationResult?,
        installerStatus: Int?,
        installerStatusMessage: String?,
        canRequestPackageInstalls: Boolean,
        fallbackErrorText: String? = null,
    ): FailureDiagnosticsReport {
        val statusName = installerStatus?.let { parsePackageInstallerStatusName(it) }
        val msgLower = installerStatusMessage.orEmpty().lowercase(Locale.US)
        val errLower = fallbackErrorText.orEmpty().lowercase(Locale.US)
        val combinedLower = "$msgLower\n$errLower"
        val causes = mutableListOf<DiagnosedCause>()

        // 1. Unknown-sources permission: ONLY when canRequestPackageInstalls() == false
        if (!canRequestPackageInstalls) {
            causes += DiagnosedCause(
                id = "apk_install_permission",
                title = "Unknown sources install permission is disabled",
                likelihood = CauseLikelihood.HIGH,
                likelihoodScore = 95,
                suggestedFix = "Tap 'Allow Install Apps' to enable 'Install unknown apps' for USB Switcher, then tap Install APK again.",
                evidence = listOf("canRequestPackageInstalls() == false"),
            )
        }

        // 2. Signing certificate mismatch (ONLY when both certs were read and genuinely differ, or PackageInstaller reported conflict)
        val conflictMentionsCert = installerStatus == PackageInstaller.STATUS_FAILURE_CONFLICT &&
            (combinedLower.contains("sign") ||
                combinedLower.contains("cert") ||
                combinedLower.contains("incompat") ||
                combinedLower.contains("update_incompatible") ||
                combinedLower.contains("key"))
        if (preCheck?.signingKeyMismatch == true || conflictMentionsCert) {
            val ev = buildList {
                if (preCheck?.installedCertSha256?.isNotEmpty() == true) {
                    add("Installed cert: ${preCheck.installedCertSha256.first().take(23)}...")
                }
                if (preCheck?.downloadedCertSha256?.isNotEmpty() == true) {
                    add("APK cert: ${preCheck.downloadedCertSha256.first().take(23)}...")
                }
                if (statusName != null) add("PackageInstaller: $statusName")
                if (!installerStatusMessage.isNullOrBlank()) add(installerStatusMessage)
            }
            causes += DiagnosedCause(
                id = "apk_signing_key_mismatch",
                title = ApkInstallVerifier.DIFFERENT_SIGNING_KEY_MESSAGE,
                likelihood = CauseLikelihood.HIGH,
                likelihoodScore = 98,
                suggestedFix = "Uninstall the current USB Switcher app once and install the downloaded APK; future updates from tohid2025-cell/Wifi- will install in-app.",
                evidence = ev.ifEmpty { listOf("APK signature differs from installed package") },
            )
        } else if (installerStatus == PackageInstaller.STATUS_FAILURE_CONFLICT) {
            val isDowngrade = combinedLower.contains("downgrade") ||
                (preCheck?.downloadedVersionCode != null && preCheck.downloadedVersionCode <= preCheck.installedVersionCode)
            if (isDowngrade) {
                causes += DiagnosedCause(
                    id = "apk_version_downgrade",
                    title = "APK versionCode is not newer than the installed build",
                    likelihood = CauseLikelihood.HIGH,
                    likelihoodScore = 90,
                    suggestedFix = "Install only a higher versionCode release, or uninstall the current build first.",
                    evidence = listOfNotNull(
                        statusName?.let { "PackageInstaller: $it" },
                        installerStatusMessage?.takeIf { it.isNotBlank() },
                        preCheck?.downloadedVersionCode?.let { "APK code=$it <= installed code=${preCheck.installedVersionCode}" },
                    ),
                )
            } else {
                causes += DiagnosedCause(
                    id = "apk_package_conflict",
                    title = "Package conflict with currently installed build (often different signing key or conflicting signature)",
                    likelihood = CauseLikelihood.HIGH,
                    likelihoodScore = 88,
                    suggestedFix = "If this is your first install after the v1.42 keystore change, uninstall USB Switcher once and install again.",
                    evidence = listOfNotNull(
                        "PackageInstaller: $statusName",
                        installerStatusMessage?.takeIf { it.isNotBlank() },
                    ),
                )
            }
        }

        // 3. Version check failure from pre-check or message
        if ((preCheck?.downloadedVersionCode != null && preCheck.downloadedVersionCode <= preCheck.installedVersionCode) ||
            combinedLower.contains("downgrade")
        ) {
            causes += DiagnosedCause(
                id = "apk_version_not_newer",
                title = "Downloaded APK version is older or equal to installed version",
                likelihood = CauseLikelihood.HIGH,
                likelihoodScore = 90,
                suggestedFix = "Recheck GitHub Releases on tohid2025-cell/Wifi- for a newer versionCode.",
                evidence = listOfNotNull(
                    preCheck?.downloadedVersionCode?.let {
                        "Downloaded versionCode=$it <= installed ${preCheck.installedVersionCode}"
                    },
                    installerStatusMessage?.takeIf { it.isNotBlank() },
                ),
            )
        }

        // 4. Corrupt / size / SHA-256 / invalid APK
        val sizeFailed = preCheck?.checks?.firstOrNull { it.id == "file_size" && !it.passed }
        val shaFailed = preCheck?.checks?.firstOrNull { it.id == "sha256" && !it.passed }
        if (sizeFailed != null || shaFailed != null || installerStatus == PackageInstaller.STATUS_FAILURE_INVALID ||
            combinedLower.contains("parse") || combinedLower.contains("corrupt") || combinedLower.contains("invalid")
        ) {
            causes += DiagnosedCause(
                id = "apk_corrupt_or_invalid",
                title = "Downloaded APK is invalid, truncated, or failed hash verification",
                likelihood = CauseLikelihood.HIGH,
                likelihoodScore = 86,
                suggestedFix = "Tap 'Download & Install' again over a stable connection to fetch a fresh APK.",
                evidence = listOfNotNull(
                    sizeFailed?.detail,
                    shaFailed?.detail,
                    statusName?.takeIf { installerStatus == PackageInstaller.STATUS_FAILURE_INVALID }?.let { "PackageInstaller: $it" },
                    installerStatusMessage?.takeIf { it.isNotBlank() },
                ),
            )
        }

        // 5. Storage failure
        val storageFailed = preCheck?.checks?.firstOrNull { it.id == "free_storage" && !it.passed }
        if (storageFailed != null || installerStatus == PackageInstaller.STATUS_FAILURE_STORAGE || combinedLower.contains("storage")) {
            causes += DiagnosedCause(
                id = "apk_insufficient_storage",
                title = "Not enough free internal storage to install APK",
                likelihood = CauseLikelihood.HIGH,
                likelihoodScore = 84,
                suggestedFix = "Free at least 50 MB on internal storage and retry the install.",
                evidence = listOfNotNull(
                    storageFailed?.detail,
                    statusName?.takeIf { installerStatus == PackageInstaller.STATUS_FAILURE_STORAGE }?.let { "PackageInstaller: $it" },
                    installerStatusMessage?.takeIf { it.isNotBlank() },
                ),
            )
        }

        // 6. Incompatible device / SDK / ABI
        if (installerStatus == PackageInstaller.STATUS_FAILURE_INCOMPATIBLE || combinedLower.contains("incompatible") || combinedLower.contains("abi")) {
            causes += DiagnosedCause(
                id = "apk_incompatible_device",
                title = "APK is incompatible with this Android version, ABI, or device",
                likelihood = CauseLikelihood.HIGH,
                likelihoodScore = 82,
                suggestedFix = "Confirm Android 7.0+ and check release notes for supported device architectures.",
                evidence = listOfNotNull(
                    statusName?.let { "PackageInstaller: $it" },
                    installerStatusMessage?.takeIf { it.isNotBlank() },
                ),
            )
        }

        // 7. Blocked by Android policy / Play Protect / Device Owner
        if (installerStatus == PackageInstaller.STATUS_FAILURE_BLOCKED || combinedLower.contains("blocked")) {
            causes += DiagnosedCause(
                id = "apk_install_blocked",
                title = "Installation was blocked by Android security or device policy",
                likelihood = CauseLikelihood.HIGH,
                likelihoodScore = 80,
                suggestedFix = "Review any Play Protect or MDM prompt, or install via 'Open Release in Browser'.",
                evidence = listOfNotNull(
                    statusName?.let { "PackageInstaller: $it" },
                    installerStatusMessage?.takeIf { it.isNotBlank() },
                ),
            )
        }

        // 8. Aborted by user or installer dialog dismissed
        if (installerStatus == PackageInstaller.STATUS_FAILURE_ABORTED || combinedLower.contains("abort") || combinedLower.contains("cancel")) {
            causes += DiagnosedCause(
                id = "apk_install_aborted",
                title = "Installation was cancelled before completion",
                likelihood = CauseLikelihood.MEDIUM,
                likelihoodScore = 50,
                suggestedFix = "Tap 'Install APK' and confirm Update on the Android system prompt.",
                evidence = listOfNotNull(
                    statusName?.let { "PackageInstaller: $it" },
                    installerStatusMessage?.takeIf { it.isNotBlank() },
                ),
            )
        }

        // 9. Generic STATUS_FAILURE / fallback
        if (causes.isEmpty()) {
            val detail = installerStatusMessage?.takeIf { it.isNotBlank() }
                ?: preCheck?.firstFailureMessage
                ?: fallbackErrorText
                ?: "Unknown PackageInstaller failure"
            causes += DiagnosedCause(
                id = "apk_installer_failure",
                title = "Android PackageInstaller returned ${statusName ?: "an error"}",
                likelihood = CauseLikelihood.MEDIUM,
                likelihoodScore = 55,
                suggestedFix = "Retry installation, verify signing key SHA-256 on tohid2025-cell/Wifi-, or open the release in browser.",
                evidence = listOf(detail),
            )
        }

        val ranked = causes
            .distinctBy { it.id }
            .sortedWith(compareByDescending<DiagnosedCause> { it.likelihoodScore }.thenBy { it.id })

        val summaryLine = buildList {
            add("canRequestPackageInstalls=$canRequestPackageInstalls")
            statusName?.let { add("status=$it") }
            preCheck?.actualSizeBytes?.takeIf { it > 0L }?.let { add("apkBytes=$it") }
            preCheck?.downloadedVersionCode?.let { add("apkCode=$it") }
        }.joinToString(", ")

        val headlineError = when {
            preCheck?.firstFailureMessage != null -> preCheck.firstFailureMessage
            !installerStatusMessage.isNullOrBlank() && statusName != null -> "$statusName: $installerStatusMessage"
            statusName != null -> "PackageInstaller failed ($statusName)"
            !fallbackErrorText.isNullOrBlank() -> fallbackErrorText
            else -> "APK installation failed"
        }

        return FailureDiagnosticsReport(
            failingItem = "APK Update Install",
            errorText = headlineError,
            registerCounterSummary = summaryLine,
            rankedCauses = ranked,
        )
    }
}
