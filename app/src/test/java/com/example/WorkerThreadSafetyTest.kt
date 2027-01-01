package com.example

import com.example.usb.Mt7601uVpnPackets
import com.example.usb.WorkerThreadSafety
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkerThreadSafetyTest {

    @Test
    fun interruptingEmptyTxDrainQueueExitsCleanlyWithoutUncaughtException() {
        val queue = Mt7601uVpnPackets.PrioritizedTxQueue<Int>(capacity = 8)
        val running = AtomicBoolean(true)
        val uncaught = AtomicReference<Throwable?>(null)
        val debugLogs = CopyOnWriteArrayList<String>()
        val interruptFlagAfterExit = AtomicBoolean(false)

        val thread = Thread(
            {
                WorkerThreadSafety.runTxDrainLoop(
                    threadLabel = "mt7601u-vo-tx-drain",
                    queue = queue,
                    pollTimeoutMs = 5_000L,
                    isRunning = { running.get() },
                    onDebugLog = { debugLogs.add(it) },
                    onItem = {},
                )
                interruptFlagAfterExit.set(Thread.currentThread().isInterrupted)
            },
            "mt7601u-vo-tx-drain-test",
        ).apply {
            isDaemon = true
            uncaughtExceptionHandler = WorkerThreadSafety.makeWorkerExceptionHandler(
                threadLabel = "mt7601u-vo-tx-drain",
                isShuttingDown = { !running.get() },
                onDebugLog = { debugLogs.add(it) },
                onUnexpectedError = { _, t -> uncaught.set(t) },
            )
        }

        thread.start()
        Thread.sleep(60L)
        running.set(false)
        thread.interrupt()
        thread.join(2_000L)

        assertTrue("Worker thread must exit promptly after interrupt", !thread.isAlive)
        assertNull("Interrupt must not trigger uncaught exception handler", uncaught.get())
        assertTrue("Interrupt flag must be restored before exiting", interruptFlagAfterExit.get())
        assertTrue("Interrupt exit should be logged at debug level", debugLogs.any { it.contains("interrupted") })
    }

    @Test
    fun repeatedStartStopCyclesNeverLeakOrCrash() {
        val queue = Mt7601uVpnPackets.PrioritizedTxQueue<Int>(capacity = 16)
        val uncaught = CopyOnWriteArrayList<Throwable>()

        repeat(5) { cycle ->
            val running = AtomicBoolean(true)
            val seen = CopyOnWriteArrayList<Int>()
            val thread = Thread(
                {
                    WorkerThreadSafety.runTxDrainLoop(
                        threadLabel = "cycle-$cycle",
                        queue = queue,
                        pollTimeoutMs = 5_000L,
                        isRunning = { running.get() },
                        onItem = { seen.add(it) },
                    )
                },
                "mt7601u-tx-drain-cycle-$cycle",
            ).apply {
                isDaemon = true
                uncaughtExceptionHandler = WorkerThreadSafety.makeWorkerExceptionHandler(
                    threadLabel = "cycle-$cycle",
                    isShuttingDown = { !running.get() },
                    onUnexpectedError = { _, t -> uncaught.add(t) },
                )
            }

            thread.start()
            queue.offer(cycle, Mt7601uVpnPackets.TxPacketPriority.NORMAL)
            val deadline = System.currentTimeMillis() + 1_000L
            while (seen.isEmpty() && System.currentTimeMillis() < deadline) {
                Thread.sleep(10L)
            }
            assertEquals("Cycle $cycle must drain queued item", listOf(cycle), seen.toList())
            running.set(false)
            thread.interrupt()
            thread.join(2_000L)
            assertTrue("Cycle $cycle thread must stop cleanly", !thread.isAlive)
        }

        assertTrue("No unexpected exceptions allowed across cycles: $uncaught", uncaught.isEmpty())
    }

    @Test
    fun exceptionHandlerSwallowsInterruptsAndShutdownErrorsButForwardsRealErrors() {
        val forwarded = AtomicReference<Throwable?>(null)
        val shuttingDown = AtomicBoolean(false)
        val handler = WorkerThreadSafety.makeWorkerExceptionHandler(
            threadLabel = "worker",
            isShuttingDown = { shuttingDown.get() },
            onUnexpectedError = { _, t -> forwarded.set(t) },
        )

        handler.uncaughtException(Thread.currentThread(), InterruptedException("stop"))
        assertNull(forwarded.get())

        handler.uncaughtException(Thread.currentThread(), RuntimeException("wrapped", InterruptedException("inner")))
        assertNull(forwarded.get())

        shuttingDown.set(true)
        handler.uncaughtException(Thread.currentThread(), IllegalStateException("during shutdown"))
        assertNull(forwarded.get())

        shuttingDown.set(false)
        val realCrash = IllegalStateException("real bug")
        handler.uncaughtException(Thread.currentThread(), realCrash)
        assertNotNull(forwarded.get())
        assertEquals(realCrash, forwarded.get())
    }
}
