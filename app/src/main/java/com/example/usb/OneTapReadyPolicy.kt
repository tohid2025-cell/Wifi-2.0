package com.example.usb

/**
 * Pure-JVM policy and canonical step definition for One Tap Ready (Steps 1–11 hardware init
 * followed by automatic Wi-Fi scan).
 */
data class OneTapStepSpec(
    val stepNumber: Int,
    val id: String,
    val title: String,
)

object OneTapReadyPolicy {

    /**
     * Exact canonical execution order matching Driver Lab Steps 1–11 and
     * UsbSwitcherViewModel.ensureAdapterInitializedForRadio().
     */
    val ORDERED_STEPS: List<OneTapStepSpec> = listOf(
        OneTapStepSpec(stepNumber = 1, id = "mode_switch", title = "Mode Switch (148F:2878 -> 7601)"),
        OneTapStepSpec(stepNumber = 2, id = "usb_perm", title = "USB Permission (148F:7601)"),
        OneTapStepSpec(stepNumber = 3, id = "mcu_probe", title = "MCU & COM_REG0 Probe"),
        OneTapStepSpec(stepNumber = 3, id = "fw_upload", title = "Firmware Upload (mt7601u.bin)"),
        OneTapStepSpec(stepNumber = 4, id = "eeprom", title = "EEPROM & MAC Read"),
        OneTapStepSpec(stepNumber = 5, id = "mcu_test", title = "MCU Command Channel"),
        OneTapStepSpec(stepNumber = 6, id = "mac_init", title = "MAC Initialization"),
        OneTapStepSpec(stepNumber = 7, id = "bbp_wcid", title = "BBP & WCID Setup"),
        OneTapStepSpec(stepNumber = 8, id = "bbp_init", title = "Baseband (BBP) Init"),
        OneTapStepSpec(stepNumber = 9, id = "rf_init", title = "RF Radio Init"),
        OneTapStepSpec(stepNumber = 10, id = "cal", title = "Radio Calibration"),
        OneTapStepSpec(stepNumber = 11, id = "rxdc", title = "RX DC Calibration"),
    )

    /**
     * Returns true when Steps 1–11 must run before scanning Wi-Fi.
     * Once a full init completes in the current app session for the same USB device,
     * subsequent Wi-Fi scans skip re-initializing unless the dongle was detached/replugged.
     */
    fun shouldRunInit(
        adapterInitializedThisSession: Boolean,
        initializedDeviceName: String?,
        currentDeviceName: String?,
        hasFirmwareRunning: Boolean,
        hasRxdcCalResult: Boolean,
    ): Boolean {
        if (currentDeviceName.isNullOrBlank()) return true
        if (!adapterInitializedThisSession) return true
        if (initializedDeviceName != currentDeviceName) return true
        if (!hasFirmwareRunning || !hasRxdcCalResult) return true
        return false
    }

    /**
     * Builds the ordered overlay step list used when initializing via One Tap Ready.
     */
    fun initialOverlaySteps(): List<StartupInitStep> =
        ORDERED_STEPS.map { spec ->
            StartupInitStep(
                id = spec.id,
                title = spec.title,
                detail = "Waiting...",
                status = StartupStepStatus.PENDING,
            )
        }
}
