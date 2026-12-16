package com.example.usb

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Built-in Download + Upload throughput probe runnable from the hidden Speed Debug screen.
 * Uses standard java.net.HttpURLConnection (no OkHttp/Retrofit dependency required).
 */
object SpeedTestRunner {

    const val PARALLEL_CONNECTIONS = 4
    const val TARGET_TRANSFER_BYTES = 25_000_000L
    private const val MAX_DOWNLOAD_DURATION_NS = 8_000_000_000L
    private const val MAX_UPLOAD_DURATION_NS = 6_000_000_000L
    private const val MAX_WALL_DURATION_NS = 12_000_000_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var activeJob: Job? = null

    fun resolveHttpsSpeedTestUrls(rawTarget: String): Pair<String, String> {
        val cleaned = rawTarget.trim()
        if (cleaned.isEmpty()) {
            return SpeedDebugSettings.DEFAULT_SPEED_TEST_URL to SpeedDebugSettings.DEFAULT_SPEED_TEST_UPLOAD_URL
        }
        val withoutScheme = when {
            cleaned.startsWith("https://", ignoreCase = true) -> cleaned.substring(8)
            cleaned.startsWith("http://", ignoreCase = true) -> cleaned.substring(7)
            else -> cleaned
        }
        val hostPart = withoutScheme.substringBefore('/').substringBefore(':').lowercase(Locale.US)
        val isLocalRouterOrLan = hostPart == "localhost" ||
            hostPart.startsWith("192.168.") ||
            hostPart.startsWith("10.") ||
            hostPart.startsWith("127.") ||
            Regex("^172\\.(1[6-9]|2\\d|3[0-1])\\..*").matches(hostPart)
        if (hostPart.isEmpty() || isLocalRouterOrLan) {
            return SpeedDebugSettings.DEFAULT_SPEED_TEST_URL to SpeedDebugSettings.DEFAULT_SPEED_TEST_UPLOAD_URL
        }
        val downloadUrl = "https://$withoutScheme"
        val uploadUrl = if (hostPart == "speed.cloudflare.com") {
            SpeedDebugSettings.DEFAULT_SPEED_TEST_UPLOAD_URL
        } else {
            downloadUrl
        }
        return downloadUrl to uploadUrl
    }

    fun start(targetUrl: String) {
        stop()
        val (downloadUrl, uploadUrl) = resolveHttpsSpeedTestUrls(targetUrl)

        val job = scope.launch {
            var dlMbps = 0.0
            var ulMbps = 0.0
            var dlNote = "not run"
            var ulNote = "not run"
            try {
                SpeedDebugController.updateSpeedTestState(
                    running = true,
                    phase = "Downloading (${PARALLEL_CONNECTIONS}x HTTPS)...",
                    downloadMbps = 0.0,
                    uploadMbps = 0.0,
                    summary = "Running ${PARALLEL_CONNECTIONS}x HTTPS download test ($downloadUrl)...",
                )

                val dlResult = measureHttpDownload(downloadUrl) { liveDlMbps ->
                    if (isActive) {
                        SpeedDebugController.updateSpeedTestState(
                            running = true,
                            phase = "Downloading (${formatMbps(liveDlMbps)} Mbps)...",
                            downloadMbps = liveDlMbps,
                        )
                    }
                }
                dlMbps = dlResult.first
                dlNote = dlResult.second

                if (!isActive) return@launch

                SpeedDebugController.updateSpeedTestState(
                    running = true,
                    phase = "Uploading (${PARALLEL_CONNECTIONS}x HTTPS)...",
                    downloadMbps = dlMbps,
                    summary = "DL: $dlNote | Running ${PARALLEL_CONNECTIONS}x HTTPS upload test...",
                )

                val ulResult = measureHttpUpload(uploadUrl) { liveUlMbps ->
                    if (isActive) {
                        SpeedDebugController.updateSpeedTestState(
                            running = true,
                            phase = "Uploading (${formatMbps(liveUlMbps)} Mbps)...",
                            uploadMbps = liveUlMbps,
                        )
                    }
                }
                ulMbps = ulResult.first
                ulNote = ulResult.second

                val telemetry = SpeedDebugController.tickMbpsWindow()
                val summary = "DL: $dlNote | UL: $ulNote | Retries=${telemetry.txRetries} RxErr=${telemetry.rxErrors} Drops=${telemetry.drops}"
                SpeedDebugController.updateSpeedTestState(
                    running = false,
                    phase = "Completed",
                    downloadMbps = dlMbps,
                    uploadMbps = ulMbps,
                    summary = summary,
                )
            } catch (_: CancellationException) {
                SpeedDebugController.updateSpeedTestState(
                    running = false,
                    phase = "Stopped",
                    summary = "Speed test stopped (DL=${formatMbps(dlMbps)} Mbps, UL=${formatMbps(ulMbps)} Mbps).",
                )
            } catch (e: Exception) {
                SpeedDebugController.updateSpeedTestState(
                    running = false,
                    phase = "Error",
                    downloadMbps = dlMbps,
                    uploadMbps = ulMbps,
                    summary = "Speed test error: ${e.message ?: e::class.java.simpleName}",
                )
            }
        }
        activeJob = job
    }

    fun stop() {
        activeJob?.cancel()
        activeJob = null
    }

    internal suspend fun measureHttpDownload(
        urlStr: String,
        onProgressMbps: (Double) -> Unit,
    ): Pair<Double, String> = coroutineScope {
        require(urlStr.startsWith("https://", ignoreCase = true)) { "HTTPS required for speed test" }
        val url = URL(urlStr)
        val wallStartNs = System.nanoTime()
        val firstByteAtNs = AtomicLong(0L)
        val totalBytes = AtomicLong(0L)
        val lastUiNs = AtomicLong(0L)
        val lastHttpCode = AtomicInteger(-1)
        val lastError = AtomicReference<String?>(null)

        val workers = List(PARALLEL_CONNECTIONS) {
            async(Dispatchers.IO) {
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 6000
                    readTimeout = 6000
                    useCaches = false
                    setRequestProperty("Accept-Encoding", "identity")
                }
                try {
                    val code = conn.responseCode
                    lastHttpCode.compareAndSet(-1, code)
                    val stream: InputStream? = if (code in 200..399) conn.inputStream else conn.errorStream
                    if (stream == null) {
                        lastError.compareAndSet(null, "HTTPS $code (empty body)")
                        return@async
                    }
                    val buf = ByteArray(32768)
                    stream.use { input ->
                        while (isActive && totalBytes.get() < TARGET_TRANSFER_BYTES) {
                            val nowNs = System.nanoTime()
                            val firstNs = firstByteAtNs.get()
                            if (firstNs > 0L && nowNs - firstNs >= MAX_DOWNLOAD_DURATION_NS) break
                            if (nowNs - wallStartNs >= MAX_WALL_DURATION_NS) break

                            val n = input.read(buf)
                            if (n < 0) break
                            if (n > 0) {
                                val readNowNs = System.nanoTime()
                                firstByteAtNs.compareAndSet(0L, readNowNs)
                                val accumulated = totalBytes.addAndGet(n.toLong())
                                SpeedDebugController.recordRxBytes(n.toLong())
                                val prevUi = lastUiNs.get()
                                if (readNowNs - prevUi >= 250_000_000L && lastUiNs.compareAndSet(prevUi, readNowNs)) {
                                    val baseNs = firstByteAtNs.get().takeIf { it > 0L } ?: wallStartNs
                                    val elapsedSec = ((readNowNs - baseNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
                                    onProgressMbps((accumulated * 8.0) / (elapsedSec * 1_000_000.0))
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    lastError.compareAndSet(null, e.message ?: e::class.java.simpleName)
                } finally {
                    runCatching { conn.disconnect() }
                }
            }
        }
        workers.awaitAll()

        val bytes = totalBytes.get()
        if (bytes <= 0L) {
            return@coroutineScope 0.0 to "failed (${lastError.get() ?: "no data"})"
        }
        val baseNs = firstByteAtNs.get().takeIf { it > 0L } ?: wallStartNs
        val totalSec = ((System.nanoTime() - baseNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
        val mbps = (bytes * 8.0) / (totalSec * 1_000_000.0)
        onProgressMbps(mbps)
        val codeText = lastHttpCode.get().takeIf { it > 0 }?.toString() ?: "?"
        mbps to "${formatMbps(mbps)} Mbps (${bytes / 1024} KB, ${PARALLEL_CONNECTIONS}x HTTPS $codeText)"
    }

    internal suspend fun measureHttpUpload(
        urlStr: String,
        onProgressMbps: (Double) -> Unit,
    ): Pair<Double, String> = coroutineScope {
        require(urlStr.startsWith("https://", ignoreCase = true)) { "HTTPS required for speed test" }
        val url = URL(urlStr)
        val wallStartNs = System.nanoTime()
        val firstByteAtNs = AtomicLong(0L)
        val totalBytes = AtomicLong(0L)
        val lastUiNs = AtomicLong(0L)
        val lastHttpCode = AtomicInteger(-1)
        val lastError = AtomicReference<String?>(null)

        val workers = List(PARALLEL_CONNECTIONS) {
            async(Dispatchers.IO) {
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 6000
                    readTimeout = 6000
                    useCaches = false
                    setChunkedStreamingMode(32768)
                    setRequestProperty("Content-Type", "application/octet-stream")
                }
                try {
                    val payload = ByteArray(32768)
                    conn.outputStream.use { out ->
                        while (isActive && totalBytes.get() < TARGET_TRANSFER_BYTES) {
                            val nowNs = System.nanoTime()
                            val firstNs = firstByteAtNs.get()
                            if (firstNs > 0L && nowNs - firstNs >= MAX_UPLOAD_DURATION_NS) break
                            if (nowNs - wallStartNs >= MAX_WALL_DURATION_NS) break

                            out.write(payload)
                            val writeDoneNs = System.nanoTime()
                            firstByteAtNs.compareAndSet(0L, nowNs)
                            val accumulated = totalBytes.addAndGet(payload.size.toLong())
                            SpeedDebugController.recordTxBytes(payload.size.toLong())
                            val prevUi = lastUiNs.get()
                            if (writeDoneNs - prevUi >= 250_000_000L && lastUiNs.compareAndSet(prevUi, writeDoneNs)) {
                                val baseNs = firstByteAtNs.get().takeIf { it > 0L } ?: wallStartNs
                                val elapsedSec = ((writeDoneNs - baseNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
                                onProgressMbps((accumulated * 8.0) / (elapsedSec * 1_000_000.0))
                            }
                        }
                        out.flush()
                    }
                    val code = runCatching { conn.responseCode }.getOrDefault(-1)
                    if (code > 0) {
                        lastHttpCode.compareAndSet(-1, code)
                    }
                    runCatching { (if (code in 200..399) conn.inputStream else conn.errorStream)?.close() }
                } catch (e: Exception) {
                    lastError.compareAndSet(null, e.message ?: e::class.java.simpleName)
                } finally {
                    runCatching { conn.disconnect() }
                }
            }
        }
        workers.awaitAll()

        val bytes = totalBytes.get()
        if (bytes <= 0L) {
            return@coroutineScope 0.0 to "failed (${lastError.get() ?: "no data"})"
        }
        val baseNs = firstByteAtNs.get().takeIf { it > 0L } ?: wallStartNs
        val totalSec = ((System.nanoTime() - baseNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
        val mbps = (bytes * 8.0) / (totalSec * 1_000_000.0)
        onProgressMbps(mbps)
        val codeText = lastHttpCode.get().takeIf { it > 0 }?.toString() ?: "?"
        mbps to "${formatMbps(mbps)} Mbps (${bytes / 1024} KB, ${PARALLEL_CONNECTIONS}x HTTPS $codeText)"
    }

    private fun formatMbps(mbps: Double): String = "%.2f".format(Locale.US, mbps)
}
