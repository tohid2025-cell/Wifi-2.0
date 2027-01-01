package com.example

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.example.update.CachedUpdateSnapshot
import com.example.update.GitHubApiFetcher
import com.example.update.GitHubHttpResponse
import com.example.update.GitHubRepoConfig
import com.example.update.GitHubUpdateOutcome
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class UpdateRateLimitTest {

    private lateinit var app: Application

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        GitHubRepoConfig.clearCacheAndCooldownForTesting(app)
    }

    @After
    fun tearDown() {
        GitHubRepoConfig.clearCacheAndCooldownForTesting(app)
    }

    @Test
    fun `update json parsing handles valid payload missing fields and malformed json`() {
        val sha = "a".repeat(64)
        val validJson = """
            {
              "versionName": "1.49",
              "versionCode": 50,
              "releaseTag": "v1.49",
              "apkUrl": "https://github.com/tohid2025-cell/Wifi-/releases/download/v1.49/USB-Switcher-v1.49.apk",
              "size": 13500000,
              "sha256": "$sha",
              "publishedAt": "2026-12-20T00:00:00Z"
            }
        """.trimIndent()

        val parsed = GitHubRepoConfig.parseUpdateJson("tohid2025-cell/Wifi-", validJson)
        assertNotNull(parsed)
        parsed!!
        assertEquals("v1.49", parsed.tagName)
        assertEquals("1.49", parsed.cleanVersionLabel)
        assertEquals(50, parsed.parsedVersionCode)
        assertEquals(13_500_000L, parsed.apkSizeBytes)
        assertEquals(sha, parsed.expectedApkSha256)
        assertTrue(parsed.assetReady)

        // Missing size marks assetReady = false
        val missingSize = validJson.replace("13500000", "0")
        val parsedNoSize = GitHubRepoConfig.parseUpdateJson("tohid2025-cell/Wifi-", missingSize)
        assertNotNull(parsedNoSize)
        assertFalse(parsedNoSize!!.assetReady)

        // Missing version/tag and malformed JSON return null
        assertNull(GitHubRepoConfig.parseUpdateJson("tohid2025-cell/Wifi-", "{}"))
        assertNull(GitHubRepoConfig.parseUpdateJson("tohid2025-cell/Wifi-", "not json {"))
    }

    @Test
    fun `cache interval skips network within 30 min auto and 2 min manual`() {
        val now = 10_000_000L
        var calls = 0
        val countingFetcher = GitHubApiFetcher {
            calls++
            GitHubHttpResponse(code = 404)
        }
        val cached = sampleCachedSnapshot(checkedAtMs = now - 10 * 60_000L, tag = "v1.48", code = 49)

        // Auto-check 10 min after last check -> served from cache (0 network calls)
        val autoRes = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 48,
            installedVersionName = "1.47",
            manual = false,
            nowMs = now,
            cachedSnapshot = cached,
            fetcher = countingFetcher,
        )
        assertTrue(autoRes is GitHubUpdateOutcome.Success && autoRes.fromCache)
        assertEquals(0, calls)

        // Manual check 1 min after last check -> still served from cache (min 2 min)
        val recentCache = sampleCachedSnapshot(checkedAtMs = now - 60_000L, tag = "v1.48", code = 49)
        val manualSoon = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 48,
            installedVersionName = "1.47",
            manual = true,
            nowMs = now,
            cachedSnapshot = recentCache,
            fetcher = countingFetcher,
        )
        assertTrue(manualSoon is GitHubUpdateOutcome.Success && manualSoon.fromCache)
        assertEquals(0, calls)

        // Manual check 3 min after last check -> allowed to hit network
        val olderCache = sampleCachedSnapshot(checkedAtMs = now - 3 * 60_000L, tag = "v1.48", code = 49)
        val manualLater = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 48,
            installedVersionName = "1.47",
            manual = true,
            nowMs = now,
            cachedSnapshot = olderCache,
            fetcher = object : GitHubApiFetcher {
                override fun get(url: String): GitHubHttpResponse = GitHubHttpResponse(code = 404)
                override fun getWithHeaders(url: String, ifNoneMatch: String?, headOnly: Boolean): GitHubHttpResponse {
                    calls++
                    return GitHubHttpResponse(code = 404)
                }
            },
        )
        assertTrue(calls > 0)
        assertTrue(manualLater is GitHubUpdateOutcome.Error)
    }

    @Test
    fun `etag 304 conditional api fallback sends If-None-Match and reuses cached result`() {
        val now = 20_000_000L
        val cached = sampleCachedSnapshot(checkedAtMs = now - 40 * 60_000L, tag = "v1.49", code = 50, etag = "\"etag-123\"")
        var receivedIfNoneMatch: String? = null
        val fetcher = object : GitHubApiFetcher {
            override fun get(url: String): GitHubHttpResponse = GitHubHttpResponse(code = 404)
            override fun getWithHeaders(url: String, ifNoneMatch: String?, headOnly: Boolean): GitHubHttpResponse {
                return when {
                    url.endsWith("update.json") -> GitHubHttpResponse(code = 404)
                    headOnly -> GitHubHttpResponse(code = 404)
                    url.contains("api.github.com") -> {
                        receivedIfNoneMatch = ifNoneMatch
                        GitHubHttpResponse(code = 304, etag = "\"etag-123\"")
                    }
                    else -> GitHubHttpResponse(code = 404)
                }
            }
        }

        val outcome = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 48,
            installedVersionName = "1.47",
            manual = false,
            nowMs = now,
            cachedSnapshot = cached,
            fetcher = fetcher,
        )
        assertEquals("\"etag-123\"", receivedIfNoneMatch)
        assertTrue(outcome is GitHubUpdateOutcome.Success)
        outcome as GitHubUpdateOutcome.Success
        assertEquals("v1.49", outcome.releaseTag)
        assertEquals(50, outcome.parsedVersionCode)
        assertEquals("github_api_304", outcome.sourceLabel)
        assertEquals(now, outcome.checkedAtMs)
        assertTrue(outcome.updateAvailable)
    }

    @Test
    fun `rate limit detection handles 403 429 and 200 with rate limit body plus countdown`() {
        val now = 1_700_000_000_000L
        val resetEpoch = (now / 1000L) + 42L * 60L

        val r403 = GitHubRepoConfig.detectRateLimit(
            GitHubHttpResponse(
                code = 403,
                rateLimitRemaining = 0,
                rateLimitResetEpochSec = resetEpoch,
                errorDetail = "API rate limit exceeded",
            ),
            now,
        )
        assertNotNull(r403)
        assertEquals(42L, GitHubRepoConfig.formatRateLimitRemainingMinutes(r403!!.resetUntilMs, now))
        assertEquals("Too many checks. Will check again in 42 min", GitHubRepoConfig.formatRateLimitMessage(r403.resetUntilMs, now))

        val r429 = GitHubRepoConfig.detectRateLimit(
            GitHubHttpResponse(code = 429, retryAfterSec = 1800L),
            now,
        )
        assertNotNull(r429)
        assertEquals(30L, GitHubRepoConfig.formatRateLimitRemainingMinutes(r429!!.resetUntilMs, now))

        // HTTP 200 whose body mentions rate limit must STILL be detected as rate limited!
        val r200Limit = GitHubRepoConfig.detectRateLimit(
            GitHubHttpResponse(code = 200, body = "{\"message\":\"API rate limit exceeded for IP\"}"),
            now,
        )
        assertNotNull(r200Limit)
        assertEquals(200, r200Limit!!.httpStatusCode)

        // Normal HTTP 200 release JSON is NOT rate limited
        assertNull(
            GitHubRepoConfig.detectRateLimit(
                GitHubHttpResponse(code = 200, body = "{\"tag_name\":\"v1.48\"}", rateLimitRemaining = 55),
                now,
            ),
        )
    }

    @Test
    fun `rate limit cooldown stops checks preserves last known result and logs once per window`() {
        val now = 50_000_000L
        val resetUntil = now + 42L * 60_000L
        val cached = sampleCachedSnapshot(checkedAtMs = now - 60 * 60_000L, tag = "v1.49", code = 50)
        var calls = 0
        val fetcher = object : GitHubApiFetcher {
            override fun get(url: String): GitHubHttpResponse = GitHubHttpResponse(code = 404)
            override fun getWithHeaders(url: String, ifNoneMatch: String?, headOnly: Boolean): GitHubHttpResponse {
                calls++
                return GitHubHttpResponse(code = 404)
            }
        }

        val outcome = GitHubRepoConfig.checkLatestUpdateSync(
            installedVersionCode = 48,
            installedVersionName = "1.47",
            manual = false,
            nowMs = now,
            cachedSnapshot = cached,
            rateLimitResetUntilMs = resetUntil,
            fetcher = fetcher,
        )
        assertEquals(0, calls)
        assertTrue(outcome is GitHubUpdateOutcome.RateLimited)
        outcome as GitHubUpdateOutcome.RateLimited
        assertEquals("Too many checks. Will check again in 42 min", outcome.message)
        assertNotNull(outcome.lastKnownResult)
        assertEquals("v1.49", outcome.lastKnownResult!!.releaseTag)

        // Warning logs ONCE per reset window
        assertTrue(GitHubRepoConfig.consumeRateLimitLogOnce(app, resetUntil))
        assertFalse(GitHubRepoConfig.consumeRateLimitLogOnce(app, resetUntil))
        assertTrue(GitHubRepoConfig.consumeRateLimitLogOnce(app, resetUntil + 60_000L))
    }

    @Test
    fun `update checker prefers update json then releases redirect then api fallback`() {
        val now = 60_000_000L
        val hitUrls = mutableListOf<String>()

        // 1. update.json succeeds -> never calls redirect or REST API
        val jsonFetcher = object : GitHubApiFetcher {
            override fun get(url: String): GitHubHttpResponse = GitHubHttpResponse(code = 404)
            override fun getWithHeaders(url: String, ifNoneMatch: String?, headOnly: Boolean): GitHubHttpResponse {
                hitUrls += url
                return if (url.endsWith("update.json")) {
                    GitHubHttpResponse(
                        code = 200,
                        body = """{"versionName":"1.50","versionCode":51,"releaseTag":"v1.50","apkUrl":"https://github.com/tohid2025-cell/Wifi-/releases/download/v1.50/USB-Switcher-v1.50.apk","size":123456}""",
                    )
                } else {
                    GitHubHttpResponse(code = 500)
                }
            }
        }
        val r1 = GitHubRepoConfig.checkLatestUpdateSync(48, "1.47", manual = true, nowMs = now, fetcher = jsonFetcher)
        assertTrue(r1 is GitHubUpdateOutcome.Success && r1.sourceLabel == "update_json" && r1.updateAvailable)
        assertEquals(1, hitUrls.size)

        // 2. update.json missing -> falls back to releases/latest redirect Location header
        hitUrls.clear()
        val redirectFetcher = object : GitHubApiFetcher {
            override fun get(url: String): GitHubHttpResponse = GitHubHttpResponse(code = 404)
            override fun getWithHeaders(url: String, ifNoneMatch: String?, headOnly: Boolean): GitHubHttpResponse {
                hitUrls += url
                return when {
                    url.endsWith("update.json") -> GitHubHttpResponse(code = 404)
                    headOnly -> GitHubHttpResponse(
                        code = 302,
                        locationHeader = "https://github.com/tohid2025-cell/Wifi-/releases/tag/v1.51",
                    )
                    else -> GitHubHttpResponse(code = 500)
                }
            }
        }
        val r2 = GitHubRepoConfig.checkLatestUpdateSync(48, "1.47", manual = true, nowMs = now, fetcher = redirectFetcher)
        assertTrue(r2 is GitHubUpdateOutcome.Success && r2.sourceLabel == "release_redirect" && r2.releaseTag == "v1.51")
        assertFalse(hitUrls.any { it.contains("api.github.com") })

        // 3. Both update.json and redirect unavailable -> falls back to REST API
        hitUrls.clear()
        val apiFetcher = object : GitHubApiFetcher {
            override fun get(url: String): GitHubHttpResponse = GitHubHttpResponse(code = 404)
            override fun getWithHeaders(url: String, ifNoneMatch: String?, headOnly: Boolean): GitHubHttpResponse {
                hitUrls += url
                return when {
                    url.endsWith("update.json") -> GitHubHttpResponse(code = 404)
                    headOnly -> GitHubHttpResponse(code = 404)
                    url.contains("api.github.com") -> GitHubHttpResponse(
                        code = 200,
                        etag = "\"e1\"",
                        body = """{"tag_name":"v1.52","name":"v1.52","body":"versionCode: 53","assets":[{"name":"USB-Switcher-v1.52.apk","browser_download_url":"https://example.com/a.apk","size":99999,"state":"uploaded"}]}""",
                    )
                    else -> GitHubHttpResponse(code = 404)
                }
            }
        }
        val r3 = GitHubRepoConfig.checkLatestUpdateSync(48, "1.47", manual = true, nowMs = now, fetcher = apiFetcher)
        assertTrue(r3 is GitHubUpdateOutcome.Success && r3.sourceLabel == "github_api" && r3.releaseTag == "v1.52" && r3.etag == "\"e1\"")
    }

    @Test
    fun `ci make_update_json script produces valid payload parsed by GitHubUpdateChecker`() {
        val cwd = java.io.File(".").canonicalFile
        val repoRoot = listOfNotNull(cwd, cwd.parentFile, cwd.parentFile?.parentFile)
            .firstOrNull { java.io.File(it, ".github/scripts/make_update_json.py").isFile }
        assertNotNull("Could not locate .github/scripts/make_update_json.py from $cwd", repoRoot)
        repoRoot!!

        val script = java.io.File(repoRoot, ".github/scripts/make_update_json.py")
        val gradleFile = java.io.File(repoRoot, "app/build.gradle.kts")
        val certFile = java.io.File(repoRoot, "app/release.keystore.sha256")
        val tempDir = java.nio.file.Files.createTempDirectory("update_json_test").toFile()
        try {
            val dummyApk = java.io.File(tempDir, "USB-Switcher.apk").apply {
                writeBytes("DUMMY_SIGNED_APK_PAYLOAD".repeat(16).toByteArray())
            }
            val expectedSha = java.security.MessageDigest.getInstance("SHA-256")
                .digest(dummyApk.readBytes())
                .joinToString("") { "%02x".format(it) }
            val outJson = java.io.File(tempDir, "update.json")

            val proc = ProcessBuilder(
                "python3",
                script.absolutePath,
                "--gradle-file", gradleFile.absolutePath,
                "--apk", dummyApk.absolutePath,
                "--cert-fp-file", certFile.absolutePath,
                "--output", outJson.absolutePath,
                "--published-at", "2026-12-20T09:00:00Z",
            ).directory(repoRoot).redirectErrorStream(true).start()
            val output = proc.inputStream.bufferedReader().readText()
            val exitCode = proc.waitFor()
            assertEquals("make_update_json.py failed: $output", 0, exitCode)
            assertTrue(outJson.isFile)

            val rawJson = outJson.readText()
            val parsed = GitHubRepoConfig.parseUpdateJson("tohid2025-cell/Wifi-", rawJson)
            assertNotNull("GitHubUpdateChecker failed to parse generated update.json: $rawJson", parsed)
            parsed!!
            assertEquals("1.51.1", parsed.cleanVersionLabel)
            assertEquals("v1.51.1", parsed.tagName)
            assertEquals(53, parsed.parsedVersionCode)
            assertEquals(
                "https://github.com/tohid2025-cell/Wifi-/releases/download/v1.51.1/USB-Switcher-v1.51.1.apk",
                parsed.apkDownloadUrl,
            )
            assertEquals(dummyApk.length(), parsed.apkSizeBytes)
            assertEquals(expectedSha, parsed.expectedApkSha256)
            assertEquals("2026-12-20T09:00:00Z", parsed.publishedAt)
            assertTrue(parsed.assetReady)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun sampleCachedSnapshot(
        checkedAtMs: Long,
        tag: String,
        code: Int,
        etag: String? = null,
    ) = CachedUpdateSnapshot(
        repoFullName = "tohid2025-cell/Wifi-",
        remoteIdentifier = "tohid2025-cell/Wifi-:$tag",
        releaseTag = tag,
        cleanVersionLabel = tag.removePrefix("v"),
        parsedVersionCode = code,
        releaseTitle = "USB Switcher $tag",
        releaseNotes = "Notes",
        publishedAt = "2026-12-19T00:00:00Z",
        downloadUrl = "https://github.com/tohid2025-cell/Wifi-/releases/download/$tag/USB-Switcher-$tag.apk",
        hasDirectApkAsset = true,
        apkSizeBytes = 12_345_678L,
        expectedApkSha256 = null,
        assetReady = true,
        checkedAtMs = checkedAtMs,
        etag = etag,
        sourceLabel = "update_json",
    )
}
