package com.example.usb

import android.content.Context
import android.net.Uri
import com.example.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object Mt7601uFirmwareStorage {

    const val DEFAULT_FIRMWARE_URL =
        "https://git.kernel.org/pub/scm/linux/kernel/git/firmware/linux-firmware.git/plain/mediatek/mt7601u.bin"

    private const val PREFS_NAME = "mt7601u_firmware_prefs"
    private const val KEY_FIRMWARE_URL = "firmware_download_url"
    private const val KEY_FIRMWARE_SOURCE = "firmware_source_label"
    private const val FIRMWARE_DIR = "firmware"
    private const val FIRMWARE_FILE_NAME = "mt7601u.bin"
    const val BUNDLED_FIRMWARE_ASSET = "mt7601u.bin"
    const val BUNDLED_LICENSE_ASSET = "LICENCE.ralink-a-mediatek-company-firmware"
    private const val MAX_DOWNLOAD_BYTES = 1024 * 1024 // 1 MB safety cap (mt7601u.bin is ~45 KB)
    private const val TIMEOUT_MS = 15_000

    fun getSavedUrl(context: Context): String {
        val saved = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_FIRMWARE_URL, null)
        return if (saved.isNullOrBlank()) DEFAULT_FIRMWARE_URL else saved
    }

    fun saveUrl(context: Context, url: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FIRMWARE_URL, url.trim())
            .apply()
    }

    fun getFirmwareFile(context: Context): File {
        val dir = File(context.filesDir, FIRMWARE_DIR)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, FIRMWARE_FILE_NAME)
    }

    fun deleteCachedFirmware(context: Context): Boolean {
        val file = getFirmwareFile(context)
        val deleted = if (file.exists()) file.delete() else false
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_FIRMWARE_SOURCE)
            .apply()
        return deleted
    }

    fun loadBundledLicenseText(context: Context): String {
        return runCatching {
            context.assets.open(BUNDLED_LICENSE_ASSET).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrElse {
            "Ralink / MediaTek MT7601U redistributable firmware license (assets/$BUNDLED_LICENSE_ASSET)."
        }
    }

    fun loadCachedFirmware(context: Context): Result<CachedFirmwareState>? {
        val file = getFirmwareFile(context)
        if (!file.exists()) return null
        return runCatching {
            val bytes = file.readBytes()
            val image = Mt7601uProtocol.parseFirmwareImage(bytes).getOrThrow()
            val sourceLabel = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_FIRMWARE_SOURCE, "Private storage cache") ?: "Private storage cache"
            CachedFirmwareState(
                filePath = file.absolutePath,
                sourceLabel = sourceLabel,
                image = image,
            )
        }
    }

    /**
     * Loads a valid cached mt7601u.bin or automatically extracts and validates the
     * APK-bundled assets/mt7601u.bin into private storage so no manual download is needed.
     */
    fun loadBundledOrCachedFirmware(context: Context): Result<CachedFirmwareState> {
        val existing = loadCachedFirmware(context)
        if (existing != null && existing.isSuccess) {
            return existing
        }
        return runCatching {
            val bytes = context.assets.open(BUNDLED_FIRMWARE_ASSET).use { stream ->
                readBounded(stream, MAX_DOWNLOAD_BYTES)
            }
            val image = Mt7601uProtocol.parseFirmwareImage(bytes).getOrThrow()
            val dest = getFirmwareFile(context)
            dest.writeBytes(bytes)
            val label = "Bundled in APK (assets/$BUNDLED_FIRMWARE_ASSET)"
            saveSourceLabel(context, label)
            CachedFirmwareState(
                filePath = dest.absolutePath,
                sourceLabel = label,
                image = image,
            )
        }
    }

    suspend fun downloadFirmware(context: Context, urlString: String): Result<CachedFirmwareState> =
        withContext(Dispatchers.IO) {
            val trimmed = urlString.trim()
            if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
                return@withContext Result.failure(
                    IllegalArgumentException("URL must start with http:// or https://"),
                )
            }
            saveUrl(context, trimmed)

            var currentUrl = trimmed
            var redirects = 0
            while (redirects <= 5) {
                val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    instanceFollowRedirects = false
                    connectTimeout = TIMEOUT_MS
                    readTimeout = TIMEOUT_MS
                    setRequestProperty("User-Agent", "USBSwitcher-Android/${BuildConfig.VERSION_NAME}")
                }

                try {
                    val code = conn.responseCode
                    if (code in 300..399) {
                        val location = conn.getHeaderField("Location")
                            ?: return@withContext Result.failure(
                                IllegalStateException("HTTP $code redirect missing Location header"),
                            )
                        currentUrl = URL(URL(currentUrl), location).toString()
                        redirects++
                        continue
                    }

                    if (code !in 200..299) {
                        return@withContext Result.failure(
                            IllegalStateException("HTTP $code ${conn.responseMessage ?: ""}".trim()),
                        )
                    }

                    val contentType = conn.contentType?.lowercase().orEmpty()
                    if (contentType.contains("text/html")) {
                        return@withContext Result.failure(
                            IllegalStateException("Server returned HTML ($contentType) instead of firmware binary"),
                        )
                    }

                    val bytes = readBounded(conn.inputStream, MAX_DOWNLOAD_BYTES)
                    val parsed = Mt7601uProtocol.parseFirmwareImage(bytes)
                    if (parsed.isFailure) {
                        return@withContext Result.failure(
                            parsed.exceptionOrNull() ?: IllegalStateException("Invalid firmware file"),
                        )
                    }

                    val dest = getFirmwareFile(context)
                    dest.writeBytes(bytes)
                    val label = "Downloaded ($currentUrl)"
                    saveSourceLabel(context, label)
                    return@withContext Result.success(
                        CachedFirmwareState(
                            filePath = dest.absolutePath,
                            sourceLabel = label,
                            image = parsed.getOrThrow(),
                        ),
                    )
                } finally {
                    conn.disconnect()
                }
            }

            Result.failure(IllegalStateException("Too many HTTP redirects"))
        }

    suspend fun importFromUri(context: Context, uri: Uri): Result<CachedFirmwareState> =
        withContext(Dispatchers.IO) {
            runCatching {
                val bytes = context.contentResolver.openInputStream(uri)?.use { stream ->
                    readBounded(stream, MAX_DOWNLOAD_BYTES)
                } ?: error("Could not open selected file")

                val image = Mt7601uProtocol.parseFirmwareImage(bytes).getOrThrow()
                val dest = getFirmwareFile(context)
                dest.writeBytes(bytes)
                val label = "Imported (${uri.lastPathSegment ?: uri})"
                saveSourceLabel(context, label)
                CachedFirmwareState(
                    filePath = dest.absolutePath,
                    sourceLabel = label,
                    image = image,
                )
            }
        }

    private fun saveSourceLabel(context: Context, label: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FIRMWARE_SOURCE, label)
            .apply()
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) {
                throw IllegalStateException("File exceeds $maxBytes byte limit")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}

data class CachedFirmwareState(
    val filePath: String,
    val sourceLabel: String,
    val image: Mt7601uFirmwareImage,
)
