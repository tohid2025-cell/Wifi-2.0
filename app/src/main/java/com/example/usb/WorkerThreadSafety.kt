package com.example.usb

import android.util.Log
import java.util.concurrent.ThreadFactory
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared thread-safety helpers for worker threads in Mt7601uSessionEngine, Mt7601uVpnService,
 * and StandaloneVpnService. Ensures InterruptedException and shutdown-time errors exit cleanly
 * without killing the process while still forwarding real unexpected runtime errors.
 */
object WorkerThreadSafety {

    private const val TAG = "UsbSwitcherWorker"

    fun isInterruptThrowable(t: Throwable?): Boolean {
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is InterruptedException) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    fun makeWorkerExceptionHandler(
        threadLabel: String,
        isShuttingDown: () -> Boolean,
        onDebugLog: ((String) -> Unit)? = null,
        onUnexpectedError: ((Thread, Throwable) -> Unit)? = null,
    ): Thread.UncaughtExceptionHandler = Thread.UncaughtExceptionHandler { thread, throwable ->
        val shuttingDown = runCatching { isShuttingDown() }.getOrDefault(false)
        if (isInterruptThrowable(throwable) || shuttingDown) {
            val reason = if (isInterruptThrowable(throwable)) "interrupted" else "shutdown"
            val msg = "Worker thread '${thread.name}' ($threadLabel) exited during $reason: ${throwable::class.java.simpleName}"
            runCatching { Log.d(TAG, msg) }
            runCatching { onDebugLog?.invoke(msg) }
            return@UncaughtExceptionHandler
        }

        val errMsg = "Unexpected error on worker thread '${thread.name}' ($threadLabel): ${throwable::class.java.simpleName}: ${throwable.message}"
        runCatching { Log.e(TAG, errMsg, throwable) }
        runCatching { onDebugLog?.invoke(errMsg) }
        if (onUnexpectedError != null) {
            onUnexpectedError(thread, throwable)
        } else {
            Thread.getDefaultUncaughtExceptionHandler()?.uncaughtException(thread, throwable)
        }
    }

    fun logInterruptExit(threadLabel: String, onDebugLog: ((String) -> Unit)? = null) {
        val msg = "Worker thread '$threadLabel' interrupted during stop/disconnect; exiting quietly"
        runCatching { Log.d(TAG, msg) }
        runCatching { onDebugLog?.invoke(msg) }
    }

    fun makeDaemonThreadFactory(
        baseName: String,
        isShuttingDown: () -> Boolean,
        onDebugLog: ((String) -> Unit)? = null,
        onUnexpectedError: ((Thread, Throwable) -> Unit)? = null,
    ): ThreadFactory {
        val seq = AtomicInteger(0)
        return ThreadFactory { runnable ->
            val idx = seq.incrementAndGet()
            val name = if (idx == 1) baseName else "$baseName-$idx"
            Thread(runnable, name).apply {
                isDaemon = true
                uncaughtExceptionHandler = makeWorkerExceptionHandler(
                    threadLabel = name,
                    isShuttingDown = isShuttingDown,
                    onDebugLog = onDebugLog,
                    onUnexpectedError = onUnexpectedError,
                )
            }
        }
    }

    /**
     * Reusable queue drain loop shared by Mt7601uSessionEngine TX threads and unit tests.
     * Catches InterruptedException, restores the interrupt flag, logs at debug level, and exits.
     */
    fun <T> runTxDrainLoop(
        threadLabel: String,
        queue: Mt7601uVpnPackets.PrioritizedTxQueue<T>,
        pollTimeoutMs: Long = 100L,
        isRunning: () -> Boolean,
        onDebugLog: ((String) -> Unit)? = null,
        onItem: (T) -> Unit,
    ) {
        while (isRunning() && !Thread.currentThread().isInterrupted) {
            val first = try {
                queue.poll(pollTimeoutMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                logInterruptExit(threadLabel, onDebugLog)
                break
            } ?: continue

            if (!isRunning()) break
            onItem(first)
        }
    }
}
