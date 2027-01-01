package com.example

import com.example.usb.SpeedDebugController
import com.example.usb.SpeedTestHistoryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedTestHistoryTest {

    @Test
    fun `speed test history prepends entries caps at 20 preserves across resetCounters and clears cleanly`() {
        SpeedDebugController.clearSpeedTestHistory()
        assertTrue(SpeedDebugController.telemetry.value.speedTestHistory.isEmpty())

        for (i in 1..25) {
            SpeedDebugController.recordSpeedTestResult(
                SpeedTestHistoryEntry(
                    timestampMs = 1_700_000_000_000L + i * 1000L,
                    downloadMbps = i.toDouble(),
                    uploadMbps = i * 0.5,
                    summary = "Run #$i",
                    succeeded = i % 2 == 0,
                ),
            )
        }

        val afterBatch = SpeedDebugController.telemetry.value.speedTestHistory
        assertEquals(20, afterBatch.size)
        assertEquals("Run #25", afterBatch.first().summary)
        assertEquals("Run #6", afterBatch.last().summary)

        // resetCounters keeps speed test history intact
        SpeedDebugController.resetCounters()
        val afterReset = SpeedDebugController.telemetry.value.speedTestHistory
        assertEquals(20, afterReset.size)
        assertEquals("Run #25", afterReset.first().summary)

        // clearSpeedTestHistory empties it cleanly
        SpeedDebugController.clearSpeedTestHistory()
        assertTrue(SpeedDebugController.telemetry.value.speedTestHistory.isEmpty())
    }
}
