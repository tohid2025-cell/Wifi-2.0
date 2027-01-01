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
    internal const val UPLOAD_CONFIRMED_BATCH_BYTES = 131_072 // 128 KB per server-ACKed POST batch
    const val FAST_COM_URL = "https://fast.com"
    private const val MAX_DOWNLOAD_DURATION_NS = 8_000_000_000L
    private const val MAX_UPLOAD_DURATION_NS = 6_000_000_000L
    private const val MAX_WALL_DURATION_NS = 12_000_000_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var activeJob: Job? = null

    fun isDongleVpnReady(): Boolean =
        Mt7601uSessionController.isDataPathReady() &&
            Mt7601uVpnController.isActive() &&
            Mt7601uVpnController.currentVpnNetwork() != null

    fun disconnectedReasonOrNull(): String? {
        if (!Mt7601uSessionController.isDataPathReady()) {
            return "Dongle Wi-Fi is not connected. Connect dongle Wi-Fi + VPN first."
        }
        if (!Mt7601uVpnController.isActive() || Mt7601uVpnController.currentVpnNetwork() == null) {
            return "Dongle VPN tunnel is not active. Connect Wi-Fi & VPN first."
        }
        return null
    }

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
        val blockedReason = disconnectedReasonOrNull()
        if (blockedReason != null) {
            SpeedDebugController.updateSpeedTestState(
                running = false,
                phase = "Not connected",
                downloadMbps = 0.0,
                uploadMbps = 0.0,
                summary = blockedReason,
            )
            return
        }

        val (downloadUrl, uploadUrl) = resolveHttpsSpeedTestUrls(targetUrl)

        val job = scope.launch {
            var dlMbps = 0.0
            var ulMbps = 0.0
            var dlNote = "not run"
            var ulNote = "not run"
            try {
                SpeedDebugController.updateSpeedTestState(
                    running = true,
                    phase = "Downloading (via dongle VPN)...",
                    downloadMbps = 0.0,
                    uploadMbps = 0.0,
                    summary = "Running ${PARALLEL_CONNECTIONS}x HTTPS download test over dongle VPN ($downloadUrl)...",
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
                val midReason = disconnectedReasonOrNull()
                if (midReason != null) {
                    val midSummary = "$midReason (DL before drop: $dlNote)"
                    SpeedDebugController.recordSpeedTestResult(
                        SpeedTestHistoryEntry(
                            timestampMs = System.currentTimeMillis(),
                            downloadMbps = dlMbps,
                            uploadMbps = 0.0,
                            summary = midSummary,
                            succeeded = false,
                        ),
                    )
                    SpeedDebugController.updateSpeedTestState(
                        running = false,
                        phase = "Disconnected",
                        downloadMbps = dlMbps,
                        uploadMbps = 0.0,
                        summary = midSummary,
                    )
                    return@launch
                }

                SpeedDebugController.updateSpeedTestState(
                    running = true,
                    phase = "Uploading (via dongle VPN)...",
                    downloadMbps = dlMbps,
                    summary = "DL: $dlNote | Running ${PARALLEL_CONNECTIONS}x HTTPS upload test (server-confirmed via dongle)...",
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
                val testSucceeded = dlMbps > 0.0 || ulMbps > 0.0
                SpeedDebugController.recordSpeedTestResult(
                    SpeedTestHistoryEntry(
                        timestampMs = System.currentTimeMillis(),
                        downloadMbps = dlMbps,
                        uploadMbps = ulMbps,
                        summary = summary,
                        succeeded = testSucceeded,
                    ),
                )
                SpeedDebugController.updateSpeedTestState(
                    running = false,
                    phase = if (testSucceeded) "Completed" else "Failed",
                    downloadMbps = dlMbps,
                    uploadMbps = ulMbps,
                    summary = summary,
                )
            } catch (_: CancellationException) {
                val stoppedSummary = "Dongle speed test stopped (DL=${formatMbps(dlMbps)} Mbps, UL=${formatMbps(ulMbps)} Mbps)."
                if (dlMbps > 0.0 || ulMbps > 0.0) {
                    SpeedDebugController.recordSpeedTestResult(
                        SpeedTestHistoryEntry(
                            timestampMs = System.currentTimeMillis(),
                            downloadMbps = dlMbps,
                            uploadMbps = ulMbps,
                            summary = stoppedSummary,
                            succeeded = false,
                        ),
                    )
                }
                SpeedDebugController.updateSpeedTestState(
                    running = false,
                    phase = "Stopped",
                    summary = stoppedSummary,
                )
            } catch (e: Exception) {
                val errSummary = "Dongle speed test error: ${e.message ?: e::class.java.simpleName}"
                SpeedDebugController.recordSpeedTestResult(
                    SpeedTestHistoryEntry(
                        timestampMs = System.currentTimeMillis(),
                        downloadMbps = dlMbps,
                        uploadMbps = ulMbps,
                        summary = errSummary,
                        succeeded = false,
                    ),
                )
                SpeedDebugController.updateSpeedTestState(
                    running = false,
                    phase = "Error",
                    downloadMbps = dlMbps,
                    uploadMbps = ulMbps,
                    summary = errSummary,
                )
            }
        }
        activeJob = job
    }

    fun stop() {
        activeJob?.cancel()
        activeJob = null
    }

    private fun openDongleBoundConnection(
        url: URL,
        connectionFactory: ((URL) -> HttpURLConnection)?,
    ): HttpURLConnection {
        if (connectionFactory != null) {
            return connectionFactory(url)
        }
        val vpnNetwork = Mt7601uVpnController.currentVpnNetwork()
            ?: throw IllegalStateException("Dongle VPN network is not active")
        if (!Mt7601uSessionController.isDataPathReady() || !Mt7601uVpnController.isActive()) {
            throw IllegalStateException("Dongle Wi-Fi + VPN disconnected")
        }
        return vpnNetwork.openConnection(url) as HttpURLConnection
    }

    internal suspend fun measureHttpDownload(
        urlStr: String,
        connectionFactory: ((URL) -> HttpURLConnection)? = null,
        isLinkAlive: () -> Boolean = ::isDongleVpnReady,
        onProgressMbps: (Double) -> Unit,
    ): Pair<Double, String> = coroutineScope {
        require(urlStr.startsWith("https://", ignoreCase = true)) { "HTTPS required for speed test" }
        if (connectionFactory == null && !isLinkAlive()) {
            return@coroutineScope 0.0 to "failed (${disconnectedReasonOrNull() ?: "dongle disconnected"})"
        }

        val url = URL(urlStr)
        val wallStartNs = System.nanoTime()
        val firstByteAtNs = AtomicLong(0L)
        val totalBytes = AtomicLong(0L)
        val lastUiNs = AtomicLong(0L)
        val lastHttpCode = AtomicInteger(-1)
        val lastError = AtomicReference<String?>(null)

        val workers = List(PARALLEL_CONNECTIONS) {
            async(Dispatchers.IO) {
                if (connectionFactory == null && !isLinkAlive()) {
                    lastError.compareAndSet(null, "dongle disconnected")
                    return@async
                }
                val conn = try {
                    openDongleBoundConnection(url, connectionFactory).apply {
                        requestMethod = "GET"
                        connectTimeout = 6000
                        readTimeout = 6000
                        useCaches = false
                        setRequestProperty("Accept-Encoding", "identity")
                    }
                } catch (e: Exception) {
                    lastError.compareAndSet(null, e.message ?: e::class.java.simpleName)
                    return@async
                }
                try {
                    val code = conn.responseCode
                    lastHttpCode.compareAndSet(-1, code)
                    if (code !in 200..299) {
                        lastError.compareAndSet(null, "HTTPS $code")
                        return@async
                    }
                    val stream: InputStream? = conn.inputStream
                    if (stream == null) {
                        lastError.compareAndSet(null, "HTTPS $code (empty body)")
                        return@async
                    }
                    val buf = ByteArray(32768)
                    stream.use { input ->
                        while (isActive && totalBytes.get() < TARGET_TRANSFER_BYTES) {
                            if (connectionFactory == null && !isLinkAlive()) {
                                lastError.compareAndSet(null, "dongle disconnected")
                                break
                            }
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
        connectionFactory: ((URL) -> HttpURLConnection)? = null,
        isLinkAlive: () -> Boolean = ::isDongleVpnReady,
        batchSizeBytes: Int = UPLOAD_CONFIRMED_BATCH_BYTES,
        onProgressMbps: (Double) -> Unit,
    ): Pair<Double, String> = coroutineScope {
        require(urlStr.startsWith("https://", ignoreCase = true)) { "HTTPS required for speed test" }
        if (connectionFactory == null && !isLinkAlive()) {
            return@coroutineScope 0.0 to "failed (${disconnectedReasonOrNull() ?: "dongle disconnected"})"
        }

        val effectiveBatchBytes = batchSizeBytes.coerceIn(16_384, 524_288)
        val url = URL(urlStr)
        val wallStartNs = System.nanoTime()
        val measureStartNs = AtomicLong(0L)
        val confirmedBytes = AtomicLong(0L)
        val lastUiNs = AtomicLong(0L)
        val lastHttpCode = AtomicInteger(-1)
        val lastError = AtomicReference<String?>(null)

        val workers = List(PARALLEL_CONNECTIONS) {
            async(Dispatchers.IO) {
                val payload = ByteArray(16384)
                while (isActive && confirmedBytes.get() < TARGET_TRANSFER_BYTES) {
                    if (connectionFactory == null && !isLinkAlive()) {
                        lastError.compareAndSet(null, "dongle disconnected")
                        break
                    }
                    val loopNowNs = System.nanoTime()
                    val firstNs = measureStartNs.get()
                    if (firstNs > 0L && loopNowNs - firstNs >= MAX_UPLOAD_DURATION_NS) break
                    if (loopNowNs - wallStartNs >= MAX_WALL_DURATION_NS) break

                    val conn = try {
                        openDongleBoundConnection(url, connectionFactory).apply {
                            requestMethod = "POST"
                            doOutput = true
                            connectTimeout = 6000
                            readTimeout = 6000
                            useCaches = false
                            setFixedLengthStreamingMode(effectiveBatchBytes)
                            setRequestProperty("Content-Type", "application/octet-stream")
                        }
                    } catch (e: Exception) {
                        lastError.compareAndSet(null, e.message ?: e::class.java.simpleName)
                        break
                    }

                    var batchOk = false
                    try {
                        measureStartNs.compareAndSet(0L, System.nanoTime())
                        conn.outputStream.use { out ->
                            var remaining = effectiveBatchBytes
                            while (remaining > 0 && isActive) {
                                val chunk = minOf(remaining, payload.size)
                                out.write(payload, 0, chunk)
                                remaining -= chunk
                            }
                            out.flush()
                        }
                        // Block until the server actually receives all bytes and sends the HTTP response code!
                        val code = conn.responseCode
                        lastHttpCode.compareAndSet(-1, code)
                        runCatching {
                            val respStream = if (code in 200..299) conn.inputStream else conn.errorStream
                            respStream?.use { s ->
                                val drainBuf = ByteArray(1024)
                                while (s.read(drainBuf) >= 0) {
                                    // drain server ACK body
                                }
                            }
                        }
                        if (code in 200..299) {
                            batchOk = true
                            val ackedAtNs = System.nanoTime()
                            val totalAcked = confirmedBytes.addAndGet(effectiveBatchBytes.toLong())
                            val prevUi = lastUiNs.get()
                            if (ackedAtNs - prevUi >= 250_000_000L && lastUiNs.compareAndSet(prevUi, ackedAtNs)) {
                                val baseNs = measureStartNs.get().takeIf { it > 0L } ?: wallStartNs
                                val elapsedSec = ((ackedAtNs - baseNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
                                onProgressMbps((totalAcked * 8.0) / (elapsedSec * 1_000_000.0))
                            }
                        } else {
                            lastError.compareAndSet(null, "HTTPS $code")
                        }
                    } catch (e: Exception) {
                        lastError.compareAndSet(null, e.message ?: e::class.java.simpleName)
                    } finally {
                        runCatching { conn.disconnect() }
                    }
                    if (!batchOk) break
                }
            }
        }
        workers.awaitAll()

        val bytes = confirmedBytes.get()
        if (bytes <= 0L) {
            return@coroutineScope 0.0 to "failed (${lastError.get() ?: "server did not confirm upload"})"
        }
        val baseNs = measureStartNs.get().takeIf { it > 0L } ?: wallStartNs
        val totalSec = ((System.nanoTime() - baseNs).coerceAtLeast(1_000_000L)) / 1_000_000_000.0
        val mbps = (bytes * 8.0) / (totalSec * 1_000_000.0)
        onProgressMbps(mbps)
        val codeText = lastHttpCode.get().takeIf { it > 0 }?.toString() ?: "?"
        mbps to "${formatMbps(mbps)} Mbps (${bytes / 1024} KB confirmed, ${PARALLEL_CONNECTIONS}x HTTPS $codeText)"
    }

    private fun formatMbps(mbps: Double): String = "%.2f".format(Locale.US, mbps)
}
