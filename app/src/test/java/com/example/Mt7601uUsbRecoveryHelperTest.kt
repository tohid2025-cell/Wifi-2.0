package com.example

import com.example.usb.Mt7601uMcuTestResult
import com.example.usb.Mt7601uMcuTester
import com.example.usb.Mt7601uUsbRecoveryHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Mt7601uUsbRecoveryHelperTest {

    @Test
    fun `shouldSkipFirmwareLoad returns true only when MT_MCU_COM_REG0 equals 1`() {
        assertTrue(Mt7601uUsbRecoveryHelper.shouldSkipFirmwareLoad(1))
        assertFalse(Mt7601uUsbRecoveryHelper.shouldSkipFirmwareLoad(0))
        assertFalse(Mt7601uUsbRecoveryHelper.shouldSkipFirmwareLoad(2))
        assertFalse(Mt7601uUsbRecoveryHelper.shouldSkipFirmwareLoad(null))
    }

    @Test
    fun `planInitialSetup skips firmware load when firmware is already running`() {
        val coldProbe = Mt7601uUsbRecoveryHelper.AdapterProbeResult(
            comReg0 = 0,
            firmwareRunning = false,
            bbpR0 = null,
            bbpReady = false,
            macSysCtrl = null,
        )
        assertEquals(
            Mt7601uUsbRecoveryHelper.InitialSetupPlan.LOAD_FIRMWARE_THEN_INIT,
            Mt7601uUsbRecoveryHelper.planInitialSetup(coldProbe),
        )

        val fwOnlyProbe = Mt7601uUsbRecoveryHelper.AdapterProbeResult(
            comReg0 = 1,
            firmwareRunning = true,
            bbpR0 = 0x00,
            bbpReady = false,
            macSysCtrl = 0,
        )
        assertEquals(
            Mt7601uUsbRecoveryHelper.InitialSetupPlan.SKIP_FIRMWARE_TEST_MCU_AND_INIT,
            Mt7601uUsbRecoveryHelper.planInitialSetup(fwOnlyProbe),
        )

        val warmProbe = Mt7601uUsbRecoveryHelper.AdapterProbeResult(
            comReg0 = 1,
            firmwareRunning = true,
            bbpR0 = 0x76,
            bbpReady = true,
            macSysCtrl = 0,
        )
        assertEquals(
            Mt7601uUsbRecoveryHelper.InitialSetupPlan.SKIP_FIRMWARE_TEST_MCU_ONLY,
            Mt7601uUsbRecoveryHelper.planInitialSetup(warmProbe),
        )
    }

    @Test
    fun `evaluateMcuOutcomeForRetry triggers one USB reset and retry then Unplug and replug`() {
        val respondedResult = Mt7601uMcuTestResult(
            responded = true,
            seq = 1,
            txHex = "08 00 11 50",
            rxHex = "04 00 01 00",
            rxBytesCount = 4,
            rxReturnCode = 4,
            elapsedMs = 5,
            parsedRxSeq = 1,
            parsedEvtType = 0,
            seqAndCmdDoneMatch = true,
            summaryHeadline = "MCU responded (CMD_DONE)",
        )
        val noResponseResult = respondedResult.copy(
            responded = false,
            rxHex = null,
            rxBytesCount = 0,
            rxReturnCode = -1,
            parsedRxSeq = null,
            parsedEvtType = null,
            seqAndCmdDoneMatch = false,
            summaryHeadline = "MCU did not respond on EP 0x85",
        )

        assertEquals(
            Mt7601uUsbRecoveryHelper.McuRetryAction.SUCCEEDED,
            Mt7601uUsbRecoveryHelper.evaluateMcuOutcomeForRetry(
                Mt7601uMcuTester.McuTestOutcome.Completed(respondedResult),
                resetAlreadyAttempted = false,
            ),
        )

        // First timeout -> reset and retry once
        assertEquals(
            Mt7601uUsbRecoveryHelper.McuRetryAction.RESET_AND_RETRY_ONCE,
            Mt7601uUsbRecoveryHelper.evaluateMcuOutcomeForRetry(
                Mt7601uMcuTester.McuTestOutcome.Completed(noResponseResult),
                resetAlreadyAttempted = false,
            ),
        )

        // First fail-fast USB pipe error -> reset and retry once
        assertEquals(
            Mt7601uUsbRecoveryHelper.McuRetryAction.RESET_AND_RETRY_ONCE,
            Mt7601uUsbRecoveryHelper.evaluateMcuOutcomeForRetry(
                Mt7601uMcuTester.McuTestOutcome.FailFastError("CMD_FUN_SET_OP", "EP 0x85", "ret=-1"),
                resetAlreadyAttempted = false,
            ),
        )

        // Second failure after reset -> Unplug and replug the dongle
        assertEquals(
            Mt7601uUsbRecoveryHelper.McuRetryAction.FAIL_REPLUG_DONGLE,
            Mt7601uUsbRecoveryHelper.evaluateMcuOutcomeForRetry(
                Mt7601uMcuTester.McuTestOutcome.Completed(noResponseResult),
                resetAlreadyAttempted = true,
            ),
        )
        assertEquals(
            Mt7601uUsbRecoveryHelper.McuRetryAction.FAIL_REPLUG_DONGLE,
            Mt7601uUsbRecoveryHelper.evaluateMcuOutcomeForRetry(
                Mt7601uMcuTester.McuTestOutcome.FailFastError("CMD_FUN_SET_OP", "EP 0x85", "ret=-1"),
                resetAlreadyAttempted = true,
            ),
        )
        assertEquals("Unplug and replug the dongle", Mt7601uUsbRecoveryHelper.REPLUG_DONGLE_MESSAGE)
    }
}
