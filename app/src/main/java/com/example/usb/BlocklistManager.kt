package com.example.usb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

data class BlocklistSource(
    val id: String,
    val name: String,
    val url: String,
    val termsSummary: String,
    val enabledByDefault: Boolean = true,
)

data class BlocklistSourceStatus(
    val source: BlocklistSource,
    val enabled: Boolean,
    val cachedDomainCount: Int,
    val lastUpdatedMs: Long?,
    val lastError: String? = null,
)

data class BlocklistManagerState(
    val wifiOnlyUpdates: Boolean = true,
    val isUpdating: Boolean = false,
    val lastGlobalUpdateMs: Long? = null,
    val lastStatusMessage: String = "Using saved lists (not downloaded yet).",
    val sources: List<BlocklistSourceStatus> = emptyList(),
)

/**
 * Manages verified keyless public blocklists with offline disk caching,
 * Wi-Fi/Ethernet-only background daily refresh, and graceful fallback to saved copies.
 * Never blocks app startup on network I/O.
 */
object BlocklistManager {

    const val PREFS_NAME = "blocklist_manager_prefs"
    private const val KEY_WIFI_ONLY = "wifi_only_updates"
    private const val KEY_LAST_GLOBAL_UPDATE_MS = "last_global_update_ms"
    private const val KEY_SRC_ENABLED_PREFIX = "src_enabled_"
    private const val KEY_SRC_UPDATED_PREFIX = "src_updated_"
    private const val KEY_SRC_COUNT_PREFIX = "src_count_"
    private const val CACHE_DIR_NAME = "domain_blocklists"
    private const val DAILY_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val MAX_DOWNLOAD_BYTES = 12L * 1024L * 1024L // 12 MB safety cap per list
    private const val MAX_DOMAINS_PER_SOURCE = 120_000

    /**
     * Verified public keyless sources (direct urlhaus.abuse.ch hostfile now requires an Auth-Key,
     * so we use the community urlhaus-filter mirror alongside Phishing Army and StevenBlack).
     */
    val VERIFIED_SOURCES: List<BlocklistSource> = listOf(
        BlocklistSource(
            id = "urlhaus_filter",
            name = "URLhaus Filter (Malware Hosts)",
            url = "https://malware-filter.gitlab.io/malware-filter/urlhaus-filter-hosts-online.txt",
            termsSummary = "Community mirror of abuse.ch URLhaus active malware hosts; free under fair use.",
            enabledByDefault = true,
        ),
        BlocklistSource(
            id = "phishing_army",
            name = "Phishing Army (Domains)",
            url = "https://phishing.army/download/phishing-army-domains.txt",
            termsSummary = "Free community phishing blocklist; updated every 3h, granular hostnames.",
            enabledByDefault = true,
        ),
        BlocklistSource(
            id = "stevenblack_hosts",
            name = "StevenBlack Unified Hosts",
            url = "https://raw.githubusercontent.com/StevenBlack/hosts/master/hosts",
            termsSummary = "MIT License · Consolidated adware and malware hosts.",
            enabledByDefault = true,
        ),
    )

    private val _state = MutableStateFlow(
        BlocklistManagerState(
            sources = VERIFIED_SOURCES.map { src ->
                BlocklistSourceStatus(
                    source = src,
                    enabled = src.enabledByDefault,
                    cachedDomainCount = 0,
                    lastUpdatedMs = null,
                )
            },
        ),
    )
    val state: StateFlow<BlocklistManagerState> = _state.asStateFlow()

    @Volatile
    private var loadedFromDisk = false

    fun loadCachedOffline(context: Context, allowEmptyReplace: Boolean = false) {
        val startGen = DomainFilter.getBlocklistGeneration()
        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, true)
        val lastGlobal = prefs.getLong(KEY_LAST_GLOBAL_UPDATE_MS, 0L).takeIf { it > 0L }
        val cacheDir = File(appCtx.filesDir, CACHE_DIR_NAME)

        val merged = HashSet<String>()
        val statuses = VERIFIED_SOURCES.map { src ->
            val srcEnabled = prefs.getBoolean(KEY_SRC_ENABLED_PREFIX + src.id, src.enabledByDefault)
            val srcUpdated = prefs.getLong(KEY_SRC_UPDATED_PREFIX + src.id, 0L).takeIf { it > 0L }
            val file = File(cacheDir, "${src.id}.txt")
            var count = prefs.getInt(KEY_SRC_COUNT_PREFIX + src.id, 0)
            if (srcEnabled && file.isFile) {
                val parsed = runCatching {
                    DomainFilter.parseBlocklistLines(file.readText(Charsets.UTF_8), MAX_DOMAINS_PER_SOURCE)
                }.getOrDefault(emptySet())
                count = parsed.size
                if (merged.size < DomainFilter.MAX_BLOCKLIST_DOMAINS) {
                    for (d in parsed) {
                        if (merged.size >= DomainFilter.MAX_BLOCKLIST_DOMAINS) break
                        merged.add(d)
                    }
                }
            } else if (!file.isFile) {
                count = 0
            }
            BlocklistSourceStatus(
                source = src,
                enabled = srcEnabled,
                cachedDomainCount = count,
                lastUpdatedMs = srcUpdated,
            )
        }
        if (merged.isNotEmpty() || allowEmptyReplace) {
            DomainFilter.replaceBlocklistDomainsIfUnchanged(merged, startGen)
        }
        loadedFromDisk = true
        val statusMsg = if (merged.isNotEmpty()) {
            "Loaded ${merged.size} blocked domains from saved lists."
        } else {
            "No saved blocklists yet. Tap Update lists on Wi-Fi/Ethernet."
        }
        _state.value = BlocklistManagerState(
            wifiOnlyUpdates = wifiOnly,
            isUpdating = false,
            lastGlobalUpdateMs = lastGlobal,
            lastStatusMessage = statusMsg,
            sources = statuses,
        )
    }

    fun setWifiOnlyUpdates(context: Context, wifiOnly: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_WIFI_ONLY, wifiOnly)
            .apply()
        _state.update { it.copy(wifiOnlyUpdates = wifiOnly) }
    }

    fun setSourceEnabled(context: Context, sourceId: String, enabled: Boolean) {
        val appCtx = context.applicationContext
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SRC_ENABLED_PREFIX + sourceId, enabled)
            .apply()
        loadCachedOffline(appCtx, allowEmptyReplace = true)
    }

    fun shouldRunDailyAutoUpdate(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_GLOBAL_UPDATE_MS, 0L)
        if (nowMs - last < DAILY_INTERVAL_MS) return false
        val wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, true)
        return if (wifiOnly) isOnWifiOrEthernet(context) else true
    }

    suspend fun maybeAutoUpdateDaily(context: Context) {
        if (!DomainFilter.isEnabled()) return
        if (!shouldRunDailyAutoUpdate(context)) return
        updateAllLists(context, manual = false)
    }

    suspend fun updateAllLists(
        context: Context,
        manual: Boolean,
    ): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        if (!loadedFromDisk) {
            loadCachedOffline(appCtx)
        }
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val wifiOnly = prefs.getBoolean(KEY_WIFI_ONLY, true)
        if (wifiOnly && !isOnWifiOrEthernet(appCtx)) {
            val msg = "Blocklist update skipped: connect to Wi-Fi or Ethernet (or turn off Wi-Fi-only)."
            _state.update { it.copy(isUpdating = false, lastStatusMessage = msg) }
            return@withContext false
        }

        _state.update { it.copy(isUpdating = true, lastStatusMessage = "Updating blocklists...") }
        val cacheDir = File(appCtx.filesDir, CACHE_DIR_NAME).apply { mkdirs() }
        var anySuccess = false
        var anyFailure = false
        val nowMs = System.currentTimeMillis()
        val updatedStatuses = mutableListOf<BlocklistSourceStatus>()

        for (src in VERIFIED_SOURCES) {
            val srcEnabled = prefs.getBoolean(KEY_SRC_ENABLED_PREFIX + src.id, src.enabledByDefault)
            val prevUpdated = prefs.getLong(KEY_SRC_UPDATED_PREFIX + src.id, 0L).takeIf { it > 0L }
            val prevCount = prefs.getInt(KEY_SRC_COUNT_PREFIX + src.id, 0)
            if (!srcEnabled) {
                updatedStatuses += BlocklistSourceStatus(
                    source = src,
                    enabled = false,
                    cachedDomainCount = prevCount,
                    lastUpdatedMs = prevUpdated,
                )
                continue
            }

            val dlResult = downloadSourceText(src.url)
            if (dlResult.isSuccess) {
                val text = dlResult.getOrNull().orEmpty()
                val parsed = DomainFilter.parseBlocklistLines(text, MAX_DOMAINS_PER_SOURCE)
                if (parsed.isNotEmpty()) {
                    val outFile = File(cacheDir, "${src.id}.txt")
                    val tmpFile = File(cacheDir, "${src.id}.txt.tmp")
                    runCatching {
                        tmpFile.writeText(parsed.joinToString("\n"), Charsets.UTF_8)
                        if (outFile.exists()) outFile.delete()
                        tmpFile.renameTo(outFile)
                    }.onFailure {
                        tmpFile.delete()
                    }
                    prefs.edit()
                        .putLong(KEY_SRC_UPDATED_PREFIX + src.id, nowMs)
                        .putInt(KEY_SRC_COUNT_PREFIX + src.id, parsed.size)
                        .apply()
                    anySuccess = true
                    updatedStatuses += BlocklistSourceStatus(
                        source = src,
                        enabled = true,
                        cachedDomainCount = parsed.size,
                        lastUpdatedMs = nowMs,
                        lastError = null,
                    )
                } else {
                    anyFailure = true
                    updatedStatuses += BlocklistSourceStatus(
                        source = src,
                        enabled = true,
                        cachedDomainCount = prevCount,
                        lastUpdatedMs = prevUpdated,
                        lastError = "List was empty, keeping saved copy.",
                    )
                }
            } else {
                anyFailure = true
                updatedStatuses += BlocklistSourceStatus(
                    source = src,
                    enabled = true,
                    cachedDomainCount = prevCount,
                    lastUpdatedMs = prevUpdated,
                    lastError = "Blocklist could not be downloaded, using the saved copy",
                )
            }
        }

        if (anySuccess) {
            prefs.edit().putLong(KEY_LAST_GLOBAL_UPDATE_MS, nowMs).apply()
        }
        loadCachedOffline(appCtx)
        val totalLoaded = DomainFilter.snapshot.value.blocklistDomainCount
        val summaryMsg = when {
            anySuccess && !anyFailure -> "Updated blocklists ($totalLoaded domains active)."
            anySuccess && anyFailure -> "Some lists could not be downloaded; keeping saved copies ($totalLoaded active)."
            manual -> "Blocklist could not be downloaded, using the saved copy."
            else -> "Blocklist could not be downloaded, using the saved copy."
        }
        _state.update {
            it.copy(
                isUpdating = false,
                lastGlobalUpdateMs = if (anySuccess) nowMs else it.lastGlobalUpdateMs,
                lastStatusMessage = summaryMsg,
                sources = updatedStatuses,
            )
        }
        anySuccess
    }

    private fun downloadSourceText(urlString: String): Result<String> = runCatching {
        val url = URL(urlString)
        require(url.protocol.equals("https", ignoreCase = true)) { "Only HTTPS blocklist URLs are allowed" }
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = TimeUnit.SECONDS.toMillis(12).toInt()
            readTimeout = TimeUnit.SECONDS.toMillis(20).toInt()
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "USBSwitcher-Android-Blocklist/1.47")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code")
            }
            val sb = StringBuilder()
            var totalBytes = 0L
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buf = CharArray(8192)
                while (true) {
                    val n = reader.read(buf)
                    if (n <= 0) break
                    totalBytes += n
                    if (totalBytes > MAX_DOWNLOAD_BYTES) break
                    sb.append(buf, 0, n)
                }
            }
            sb.toString()
        } finally {
            conn.disconnect()
        }
    }

    fun isOnWifiOrEthernet(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }
}
