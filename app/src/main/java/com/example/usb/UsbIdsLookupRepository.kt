package com.example.usb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.example.BuildConfig
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Looks up unknown USB VID:PID devices against https://www.linux-usb.org/usb.ids
 * and caches results locally in SharedPreferences + private app storage.
 *
 * Never opens, claims, or loads any driver for USB devices.
 */
object UsbIdsLookupRepository {

    const val USB_IDS_URL = "https://www.linux-usb.org/usb.ids"
    private const val PREFS_NAME = "usb_ids_lookup_cache"
    private const val CACHE_DIR = "usb_ids_cache"
    private const val CACHE_FILE_NAME = "usb.ids"
    private const val MAX_USB_IDS_BYTES = 4 * 1024 * 1024 // 4 MB safety cap
    private const val FILE_TTL_MS = 7L * 24L * 60L * 60L * 1000L // 7 days
    private const val TIMEOUT_MS = 15_000
    private const val ENTRY_SEP = "\u0001"

    fun getCachedEntry(context: Context, vendorId: Int, productId: Int): OnlineUsbIdMatch? {
        val vidPid = DongleChipCatalog.formatVidPid(vendorId, productId)
        val raw = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(vidPid, null) ?: return null
        val parts = raw.split(ENTRY_SEP)
        if (parts.size < 2) return null
        val vendor = parts[0].ifBlank { null }
        val product = parts[1].ifBlank { null }
        if (vendor == null && product == null) return null
        return OnlineUsbIdMatch(
            vidPid = vidPid,
            vendorName = vendor,
            productName = product,
            fromCache = true,
        )
    }

    private fun saveCachedEntry(context: Context, match: OnlineUsbIdMatch) {
        val encoded = "${match.vendorName.orEmpty()}$ENTRY_SEP${match.productName.orEmpty()}"
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(match.vidPid.uppercase(Locale.US), encoded)
            .apply()
    }

    fun hasInternetConnectivity(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    suspend fun lookupVendorProduct(
        context: Context,
        vendorId: Int,
        productId: Int,
        forceRefresh: Boolean = false,
    ): OnlineLookupState = withContext(Dispatchers.IO) {
        val vidPid = DongleChipCatalog.formatVidPid(vendorId, productId)

        if (!forceRefresh) {
            getCachedEntry(context, vendorId, productId)?.let { cached ->
                return@withContext OnlineLookupState.Found(cached)
            }
        }

        val cacheDir = File(context.filesDir, CACHE_DIR).apply { if (!exists()) mkdirs() }
        val usbIdsFile = File(cacheDir, CACHE_FILE_NAME)
        val isLocalFileFresh = usbIdsFile.exists() &&
            usbIdsFile.length() > 1024L &&
            (System.currentTimeMillis() - usbIdsFile.lastModified() < FILE_TTL_MS)

        if (!isLocalFileFresh || forceRefresh) {
            if (!hasInternetConnectivity(context)) {
                if (usbIdsFile.exists() && usbIdsFile.length() > 1024L) {
                    val staleParse = usbIdsFile.bufferedReader(Charsets.UTF_8).use { reader ->
                        parseUsbIdsStream(reader, vendorId, productId)
                    }
                    if (staleParse != null) {
                        val cachedMatch = staleParse.copy(fromCache = true)
                        saveCachedEntry(context, cachedMatch)
                        return@withContext OnlineLookupState.Found(cachedMatch)
                    }
                }
                return@withContext OnlineLookupState.NotFoundOrOffline("Offline (no internet connection)")
            }

            val downloadResult = downloadUsbIdsToFile(USB_IDS_URL, usbIdsFile)
            if (downloadResult.isFailure) {
                val errMsg = downloadResult.exceptionOrNull()?.message ?: "Download failed"
                // Fall back to existing file if present even when refresh failed
                if (usbIdsFile.exists() && usbIdsFile.length() > 1024L) {
                    val existing = usbIdsFile.bufferedReader(Charsets.UTF_8).use { reader ->
                        parseUsbIdsStream(reader, vendorId, productId)
                    }
                    if (existing != null) {
                        val cachedMatch = existing.copy(fromCache = true)
                        saveCachedEntry(context, cachedMatch)
                        return@withContext OnlineLookupState.Found(cachedMatch)
                    }
                }
                return@withContext OnlineLookupState.NotFoundOrOffline("Lookup failed: $errMsg")
            }
        }

        val parsed = runCatching {
            usbIdsFile.bufferedReader(Charsets.UTF_8).use { reader ->
                parseUsbIdsStream(reader, vendorId, productId)
            }
        }.getOrElse { err ->
            return@withContext OnlineLookupState.NotFoundOrOffline("Parse error: ${err.message}")
        }

        if (parsed != null) {
            val freshResult = parsed.copy(fromCache = isLocalFileFresh && !forceRefresh)
            saveCachedEntry(context, freshResult.copy(fromCache = true))
            OnlineLookupState.Found(freshResult)
        } else {
            OnlineLookupState.NotFoundOrOffline("Not listed in linux-usb.org usb.ids")
        }
    }

    private fun downloadUsbIdsToFile(urlString: String, targetFile: File): Result<Unit> {
        var currentUrl = urlString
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
                    val loc = conn.getHeaderField("Location")
                        ?: return Result.failure(IllegalStateException("HTTP $code redirect missing Location"))
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    redirects++
                    continue
                }
                if (code != HttpURLConnection.HTTP_OK) {
                    return Result.failure(IllegalStateException("HTTP $code"))
                }
                val tmpFile = File(targetFile.parentFile, "${targetFile.name}.tmp")
                var totalRead = 0
                conn.inputStream.use { input ->
                    tmpFile.outputStream().use { out ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            totalRead += n
                            if (totalRead > MAX_USB_IDS_BYTES) {
                                tmpFile.delete()
                                return Result.failure(IllegalStateException("usb.ids exceeded 4 MB cap"))
                            }
                            out.write(buf, 0, n)
                        }
                    }
                }
                if (totalRead < 1024) {
                    tmpFile.delete()
                    return Result.failure(IllegalStateException("Empty usb.ids response"))
                }
                if (targetFile.exists()) targetFile.delete()
                if (!tmpFile.renameTo(targetFile)) {
                    tmpFile.copyTo(targetFile, overwrite = true)
                    tmpFile.delete()
                }
                return Result.success(Unit)
            } catch (e: Exception) {
                return Result.failure(e)
            } finally {
                conn.disconnect()
            }
        }
        return Result.failure(IllegalStateException("Too many redirects"))
    }

    /**
     * Parses the standard linux-usb.org usb.ids stream for [vendorId]:[productId].
     * Format:
     *   VVVV  Vendor Name
     *   \tPPPP  Product Name
     *   \t\tII  Interface Name (ignored)
     */
    fun parseUsbIdsStream(
        reader: BufferedReader,
        vendorId: Int,
        productId: Int,
    ): OnlineUsbIdMatch? {
        val targetVidLower = "%04x".format(Locale.US, vendorId and 0xFFFF)
        val targetPidLower = "%04x".format(Locale.US, productId and 0xFFFF)
        val vidPid = DongleChipCatalog.formatVidPid(vendorId, productId)

        var inTargetVendor = false
        var matchedVendor: String? = null
        var matchedProduct: String? = null

        while (true) {
            val rawLine = reader.readLine() ?: break
            if (rawLine.isEmpty() || rawLine.startsWith("#")) continue

            // Class/subclass sections appear after vendor section (e.g. "C 00  ...")
            if (!rawLine.startsWith("\t") && !isVendorLine(rawLine)) {
                if (inTargetVendor) {
                    return OnlineUsbIdMatch(
                        vidPid = vidPid,
                        vendorName = matchedVendor,
                        productName = matchedProduct,
                        fromCache = false,
                    )
                }
                if (rawLine.startsWith("C ")) {
                    return if (matchedVendor != null) {
                        OnlineUsbIdMatch(vidPid, matchedVendor, matchedProduct, fromCache = false)
                    } else {
                        null
                    }
                }
                continue
            }

            if (!rawLine.startsWith("\t")) {
                // Root vendor line: "VVVV  Vendor Name"
                if (inTargetVendor) {
                    // Passed the entire block of our target vendor without finding a matching PID
                    return OnlineUsbIdMatch(
                        vidPid = vidPid,
                        vendorName = matchedVendor,
                        productName = null,
                        fromCache = false,
                    )
                }
                val lineVid = rawLine.substring(0, 4).lowercase(Locale.US)
                if (lineVid == targetVidLower) {
                    inTargetVendor = true
                    matchedVendor = rawLine.substring(4).trim().ifEmpty { null }
                }
            } else if (inTargetVendor && !rawLine.startsWith("\t\t")) {
                // Single-tab product line: "\tPPPP  Product Name"
                val trimmed = rawLine.substring(1)
                if (isFourHexPrefix(trimmed)) {
                    val linePid = trimmed.substring(0, 4).lowercase(Locale.US)
                    if (linePid == targetPidLower) {
                        matchedProduct = trimmed.substring(4).trim().ifEmpty { null }
                        return OnlineUsbIdMatch(
                            vidPid = vidPid,
                            vendorName = matchedVendor,
                            productName = matchedProduct,
                            fromCache = false,
                        )
                    }
                }
            }
        }

        return if (matchedVendor != null) {
            OnlineUsbIdMatch(
                vidPid = vidPid,
                vendorName = matchedVendor,
                productName = matchedProduct,
                fromCache = false,
            )
        } else {
            null
        }
    }

    private fun isVendorLine(line: String): Boolean = isFourHexPrefix(line)

    private fun isFourHexPrefix(s: String): Boolean {
        if (s.length < 5) return false
        for (i in 0 until 4) {
            val c = s[i]
            val isHex = (c in '0'..'9') || (c in 'a'..'f') || (c in 'A'..'F')
            if (!isHex) return false
        }
        return s[4] == ' ' || s[4] == '\t'
    }
}
