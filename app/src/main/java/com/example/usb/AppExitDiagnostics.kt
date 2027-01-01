package com.example.usb

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

data class ExitReasonNotice(
    val plainReason: String,
    val lastStep: String,
    val timestampMs: Long,
    val rawDetails: String,
    val isAbnormal: Boolean,
) {
    fun formatBannerText(): String {
        val stepPart = lastStep.trim().takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
        return if (stepPart != null) {
            "Last time the app closed because: $plainReason (during: $stepPart)"
        } else {
            "Last time the app closed because: $plainReason"
        }
    }

    fun formatCopyDetails(): String {
        val timeStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(timestampMs))
        return buildString {
            appendLine(formatBannerText())
            appendLine("Time: $timeStr")
            if (rawDetails.isNotBlank()) {
                appendLine(rawDetails.trim())
            }
        }.trim()
    }
}

object ExitReasonMapper {
    // Mirror of Android ApplicationExitInfo constants so this object is 100% pure-JVM testable.
    const val REASON_UNKNOWN = 0
    const val REASON_EXIT_SELF = 1
    const val REASON_SIGNALED = 2
    const val REASON_LOW_MEMORY = 3
    const val REASON_CRASH = 4
    const val REASON_CRASH_NATIVE = 5
    const val REASON_ANR = 6
    const val REASON_INITIALIZATION_FAILURE = 7
    const val REASON_PERMISSION_CHANGE = 8
    const val REASON_EXCESSIVE_RESOURCE_USAGE = 9
    const val REASON_USER_REQUESTED = 10
    const val REASON_USER_STOPPED = 11
    const val REASON_DEPENDENCY_DIED = 12
    const val REASON_OTHER = 13
    const val REASON_FREEZER = 14
    const val REASON_PACKAGE_STATE_CHANGE = 15
    const val REASON_PACKAGE_UPDATED = 16

    fun mapApi30Reason(reasonCode: Int, description: String? = null): Pair<String, Boolean> {
        val descLower = description.orEmpty().lowercase(Locale.US)
        return when (reasonCode) {
            REASON_ANR -> "the app stopped responding" to true
            REASON_CRASH -> "an unexpected app error occurred" to true
            REASON_CRASH_NATIVE -> "a low-level crash occurred" to true
            REASON_LOW_MEMORY -> "the system ran out of memory" to true
            REASON_EXCESSIVE_RESOURCE_USAGE -> "the system stopped it for high resource use" to true
            REASON_INITIALIZATION_FAILURE -> "the app failed during startup" to true
            REASON_SIGNALED -> "the system closed the process unexpectedly" to true
            REASON_PERMISSION_CHANGE -> "an app permission changed" to true
            REASON_DEPENDENCY_DIED -> "a system service it depended on stopped" to true
            REASON_FREEZER -> "the system froze and closed it in the background" to true
            REASON_USER_REQUESTED -> {
                if (descLower.contains("swipe") || descLower.contains("remove task") || descLower.contains("user")) {
                    "it was closed by the user" to false
                } else {
                    "it was closed by the user or system" to false
                }
            }
            REASON_USER_STOPPED -> "it was force-stopped" to true
            REASON_PACKAGE_UPDATED -> "the app was updated" to false
            REASON_PACKAGE_STATE_CHANGE -> "the app state changed on the phone" to false
            REASON_EXIT_SELF -> "it closed normally" to false
            REASON_OTHER -> "the system closed it" to true
            else -> "it closed unexpectedly" to true
        }
    }

    fun mapLegacyExit(
        hadCrashTrace: Boolean,
        wasCleanShutdown: Boolean,
        stuckStage: String?,
    ): Pair<String, Boolean> = when {
        hadCrashTrace -> "an unexpected app error occurred" to true
        !stuckStage.isNullOrBlank() -> "it got stuck while $stuckStage" to true
        !wasCleanShutdown -> "the system closed it or it stopped unexpectedly" to true
        else -> "it closed normally" to false
    }

    fun formatImportanceName(importance: Int): String = when (importance) {
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> "FOREGROUND"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> "FOREGROUND_SERVICE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE -> "VISIBLE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE -> "PERCEPTIBLE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_SERVICE -> "SERVICE"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> "CACHED"
        ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE -> "GONE"
        else -> "IMPORTANCE_$importance"
    }
}

object AppExitTracker {
    private const val PREFS_NAME = "usb_switcher_exit_tracker"
    private const val KEY_CLEAN_SHUTDOWN = "clean_shutdown"
    private const val KEY_LAST_STEP = "last_active_step"
    private const val KEY_LAST_STEP_TIME = "last_active_step_ms"
    private const val KEY_LAST_EXIT_TS_SHOWN = "last_exit_ts_shown"
    private const val KEY_STUCK_STAGE = "stuck_stage_note"
    private const val KEY_STUCK_STAGE_TS = "stuck_stage_ts"
    private const val KEY_STUCK_DETAIL = "stuck_stage_detail"
    private const val CRASH_FILE_NAME = "last_crash.log"

    private val installed = AtomicBoolean(false)
    @Volatile
    private var appContextRef: Context? = null
    @Volatile
    private var currentStepMemory: String = "App startup"
    @Volatile
    var didRestartAfterAbnormalExit: Boolean = false
        private set
    @Volatile
    var lastExitNotice: ExitReasonNotice? = null
        private set

    fun install(context: Context) {
        val ctx = context.applicationContext
        appContextRef = ctx
        if (!installed.compareAndSet(false, true)) return

        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val previousClean = prefs.getBoolean(KEY_CLEAN_SHUTDOWN, true)
        val previousStep = prefs.getString(KEY_LAST_STEP, null).orEmpty().ifBlank { "App startup" }
        val previousStepMs = prefs.getLong(KEY_LAST_STEP_TIME, System.currentTimeMillis())
        val previousStuckStage = prefs.getString(KEY_STUCK_STAGE, null)
        val previousStuckTs = prefs.getLong(KEY_STUCK_STAGE_TS, 0L)
        val previousStuckDetail = prefs.getString(KEY_STUCK_DETAIL, null).orEmpty()
        val lastShownTs = prefs.getLong(KEY_LAST_EXIT_TS_SHOWN, 0L)

        // Read crash trace file if previous process crashed via uncaught exception
        val crashFile = File(ctx.filesDir, CRASH_FILE_NAME)
        val savedCrash = runCatching {
            if (crashFile.isFile && crashFile.length() > 0L) crashFile.readText().take(4000) else null
        }.getOrNull()

        // Mark this session as in-progress (not cleanly shut down yet)
        prefs.edit()
            .putBoolean(KEY_CLEAN_SHUTDOWN, false)
            .remove(KEY_STUCK_STAGE)
            .remove(KEY_STUCK_STAGE_TS)
            .remove(KEY_STUCK_DETAIL)
            .apply()

        val detected = detectPreviousExit(
            context = ctx,
            previousClean = previousClean,
            previousStep = previousStep,
            previousStepMs = previousStepMs,
            previousStuckStage = previousStuckStage,
            previousStuckTs = previousStuckTs,
            previousStuckDetail = previousStuckDetail,
            savedCrash = savedCrash,
            lastShownTs = lastShownTs,
        )
        if (detected != null) {
            lastExitNotice = detected
            didRestartAfterAbnormalExit = detected.isAbnormal
            prefs.edit().putLong(KEY_LAST_EXIT_TS_SHOWN, detected.timestampMs).apply()
            // Clear consumed crash file once captured into notice
            if (savedCrash != null) {
                runCatching { crashFile.delete() }
            }
        } else {
            didRestartAfterAbnormalExit = !previousClean
        }

        // Install global uncaught exception handler chaining to default
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val sw = StringWriter()
                throwable.printStackTrace(PrintWriter(sw))
                val stack = sw.toString().take(3500)
                val step = currentStepMemory
                val content = buildString {
                    appendLine("Thread: ${thread.name}")
                    appendLine("Step: $step")
                    appendLine("TimeMs: ${System.currentTimeMillis()}")
                    appendLine(stack)
                }
                File(ctx.filesDir, CRASH_FILE_NAME).writeText(content)
                ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_LAST_STEP, step)
                    .putLong(KEY_LAST_STEP_TIME, System.currentTimeMillis())
                    .putBoolean(KEY_CLEAN_SHUTDOWN, false)
                    .commit()
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    private fun detectPreviousExit(
        context: Context,
        previousClean: Boolean,
        previousStep: String,
        previousStepMs: Long,
        previousStuckStage: String?,
        previousStuckTs: Long,
        previousStuckDetail: String,
        savedCrash: String?,
        lastShownTs: Long,
    ): ExitReasonNotice? {
        if (savedCrash != null) {
            val ts = System.currentTimeMillis().takeIf { previousStepMs <= 0L } ?: previousStepMs
            val stepFromCrash = savedCrash.lineSequence()
                .firstOrNull { it.startsWith("Step: ") }
                ?.removePrefix("Step: ")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: previousStep
            return ExitReasonNotice(
                plainReason = "an unexpected app error occurred",
                lastStep = stepFromCrash,
                timestampMs = ts,
                rawDetails = savedCrash,
                isAbnormal = true,
            )
        }

        if (!previousStuckStage.isNullOrBlank() && previousStuckTs > lastShownTs) {
            return ExitReasonNotice(
                plainReason = "it got stuck at $previousStuckStage",
                lastStep = previousStuckStage,
                timestampMs = previousStuckTs,
                rawDetails = previousStuckDetail.ifBlank { "Stage watchdog timed out at: $previousStuckStage" },
                isAbnormal = true,
            )
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val exitInfo: ApplicationExitInfo? = runCatching {
                am?.getHistoricalProcessExitReasons(context.packageName, 0, 1)?.firstOrNull()
            }.getOrNull()
            if (exitInfo != null && exitInfo.timestamp > lastShownTs) {
                val (plain, abnormal) = ExitReasonMapper.mapApi30Reason(
                    reasonCode = exitInfo.reason,
                    description = exitInfo.description,
                )
                if (!abnormal) return null
                val raw = buildString {
                    appendLine("ReasonCode: ${exitInfo.reason}")
                    appendLine("Importance: ${ExitReasonMapper.formatImportanceName(exitInfo.importance)} (${exitInfo.importance})")
                    appendLine("Status: ${exitInfo.status}")
                    if (!exitInfo.description.isNullOrBlank()) {
                        appendLine("Description: ${exitInfo.description}")
                    }
                    if (exitInfo.pss > 0L) appendLine("PSS: ${exitInfo.pss} KB")
                }.trim()
                return ExitReasonNotice(
                    plainReason = plain,
                    lastStep = previousStep,
                    timestampMs = exitInfo.timestamp,
                    rawDetails = raw,
                    isAbnormal = true,
                )
            }
        }

        val (legacyPlain, legacyAbnormal) = ExitReasonMapper.mapLegacyExit(
            hadCrashTrace = false,
            wasCleanShutdown = previousClean,
            stuckStage = previousStuckStage,
        )
        if (!legacyAbnormal) return null
        return ExitReasonNotice(
            plainReason = legacyPlain,
            lastStep = previousStep,
            timestampMs = previousStepMs,
            rawDetails = "cleanShutdown=$previousClean, api=${Build.VERSION.SDK_INT}",
            isAbnormal = true,
        )
    }

    fun setActiveStep(step: String) {
        currentStepMemory = step
        val ctx = appContextRef ?: return
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_STEP, step)
            .putLong(KEY_LAST_STEP_TIME, System.currentTimeMillis())
            .apply()
    }

    fun recordStuckStage(stage: String, detail: String) {
        val ctx = appContextRef ?: return
        val now = System.currentTimeMillis()
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STUCK_STAGE, stage)
            .putLong(KEY_STUCK_STAGE_TS, now)
            .putString(KEY_STUCK_DETAIL, detail.take(1500))
            .putString(KEY_LAST_STEP, stage)
            .putLong(KEY_LAST_STEP_TIME, now)
            .apply()
    }

    fun markCleanShutdown() {
        val ctx = appContextRef ?: return
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CLEAN_SHUTDOWN, true)
            .apply()
    }

    fun dismissCurrentNotice() {
        lastExitNotice = null
    }
}

/**
 * Lightweight main-thread ANR watchdog.
 * Posts a heartbeat runnable to the main Handler every [pollIntervalMs];
 * if the main thread fails to respond within [timeoutMs], invokes [onAnrDetected]
 * with the current active step and main-thread stack trace.
 */
class AnrWatchdog(
    private val timeoutMs: Long = 5_000L,
    private val pollIntervalMs: Long = 2_000L,
    private val currentStepProvider: () -> String,
    private val onAnrDetected: (step: String, blockedMs: Long, stackTrace: String) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)
    @Volatile
    private var tick = 0
    @Volatile
    private var lastReportedTick = -1
    private var thread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({
            while (running.get()) {
                val expected = tick + 1
                val postedAt = System.currentTimeMillis()
                mainHandler.post { tick = expected }
                try {
                    Thread.sleep(timeoutMs)
                } catch (_: InterruptedException) {
                    break
                }
                if (running.get() && tick != expected && lastReportedTick != expected) {
                    lastReportedTick = expected
                    val blockedMs = System.currentTimeMillis() - postedAt
                    val mainThread = Looper.getMainLooper().thread
                    val stack = mainThread.stackTrace.take(16).joinToString("\n") { "  at $it" }
                    val step = currentStepProvider()
                    onAnrDetected(step, blockedMs, stack)
                }
                try {
                    Thread.sleep(pollIntervalMs)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "UsbSwitcher-ANR-Watchdog").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        thread?.interrupt()
        thread = null
    }
}
