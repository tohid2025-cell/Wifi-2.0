package com.example.usb

import android.hardware.usb.UsbConstants
import com.example.update.UpdateUiState

object UsbTargetConstants {
    const val TARGET_VID = 0x148F
    const val TARGET_MASS_STORAGE_PID = 0x2878
    const val TARGET_WIFI_PID = 0x7601

    const val MASS_STORAGE_CLASS = 0x08
    const val MASS_STORAGE_SUBCLASS_SCSI = 0x06
    const val MASS_STORAGE_PROTOCOL_BOT = 0x50

    const val EXPECTED_EP_IN_ADDR = 0x84
    const val EXPECTED_EP_OUT_ADDR = 0x08
    const val EXPECTED_MAX_PACKET = 512

    const val USB_BULK_TIMEOUT_MS = 2500
    const val REENUMERATION_WAIT_MS = 12000L
}

enum class LogLevel {
    INFO,
    STEP,
    TX,
    RX,
    SUCCESS,
    WARN,
    ERROR,
}

data class LogEntry(
    val id: Long,
    val timestamp: String,
    val level: LogLevel,
    val title: String,
    val detail: String? = null,
)

data class UsbEndpointSummary(
    val address: Int,
    val direction: Int,
    val type: Int,
    val maxPacketSize: Int,
) {
    fun addressHex(): String = "0x%02X".format(address)

    fun directionLabel(): String =
        if (direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"

    fun typeLabel(): String = when (type) {
        UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
        UsbConstants.USB_ENDPOINT_XFER_INT -> "INT"
        UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOC"
        else -> "CTRL"
    }
}

data class UsbInterfaceSummary(
    val id: Int,
    val interfaceClass: Int,
    val interfaceSubclass: Int,
    val interfaceProtocol: Int,
    val endpoints: List<UsbEndpointSummary>,
) {
    fun tripleHex(): String =
        "0x%02X / 0x%02X / 0x%02X".format(interfaceClass, interfaceSubclass, interfaceProtocol)
}

data class UsbDeviceSummary(
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String?,
    val manufacturerName: String?,
    val hasPermission: Boolean,
    val interfaces: List<UsbInterfaceSummary>,
) {
    fun vidPidHex(): String = "%04X:%04X".format(vendorId, productId)
    val isMassStorageTarget: Boolean
        get() = vendorId == UsbTargetConstants.TARGET_VID &&
            productId == UsbTargetConstants.TARGET_MASS_STORAGE_PID
    val isWifiTarget: Boolean
        get() = vendorId == UsbTargetConstants.TARGET_VID &&
            productId == UsbTargetConstants.TARGET_WIFI_PID
}

data class SwitchMessagePreset(
    val id: String,
    val name: String,
    val description: String,
    val hexPayload: String,
    val secondaryHexPayload: String? = null,
)

data class FirmwareUiState(
    val downloadUrl: String = Mt7601uFirmwareStorage.DEFAULT_FIRMWARE_URL,
    val isDownloading: Boolean = false,
    val isUploading: Boolean = false,
    val cachedFirmware: CachedFirmwareState? = null,
    val firmwareRunning: Boolean? = null,
    val lastComReg0Value: Int? = null,
    val chunkPayloadBytes: Int = FirmwareLoaderKnownGood.DEFAULT_CHUNK_PAYLOAD_BYTES,
    val useUsbRequestUrb: Boolean = FirmwareLoaderKnownGood.DEFAULT_USE_USB_REQUEST_URB,
    val skipVendorReset: Boolean = FirmwareLoaderKnownGood.DEFAULT_SKIP_VENDOR_RESET,
    val statusNote: String? = null,
)

data class Mt7601uEepromResult(
    val chipId: Int,
    val eepromVersion: Int,
    val faeVersion: Int,
    val macAddress: String,
    val rawBytes: ByteArray,
    val efuseSelPresent: Boolean,
) {
    fun first64HexDump(): String = Mt7601uEepromReader.formatRawDumpLines(rawBytes, 64)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Mt7601uEepromResult) return false
        return chipId == other.chipId &&
            eepromVersion == other.eepromVersion &&
            faeVersion == other.faeVersion &&
            macAddress == other.macAddress &&
            rawBytes.contentEquals(other.rawBytes) &&
            efuseSelPresent == other.efuseSelPresent
    }

    override fun hashCode(): Int {
        var result = chipId
        result = 31 * result + eepromVersion
        result = 31 * result + faeVersion
        result = 31 * result + macAddress.hashCode()
        result = 31 * result + rawBytes.contentHashCode()
        result = 31 * result + efuseSelPresent.hashCode()
        return result
    }
}

data class Mt7601uMcuTestResult(
    val responded: Boolean,
    val seq: Int,
    val txHex: String,
    val rxHex: String?,
    val rxBytesCount: Int,
    val rxReturnCode: Int,
    val elapsedMs: Long,
    val parsedRxSeq: Int?,
    val parsedEvtType: Int?,
    val seqAndCmdDoneMatch: Boolean,
    val summaryHeadline: String,
)

data class Mt7601uMacRegMismatch(
    val registerName: String,
    val offset: Int,
    val writtenValue: Int,
    val readBackValue: Int,
)

data class Mt7601uMacInitResult(
    val macAddress: String,
    val registersWritten: Int,
    val mismatches: List<Mt7601uMacRegMismatch>,
    val rxEndpointAddress: Int,
    val rxMaxPacketSize: Int,
    val rxUrbSize: Int,
    val usbDmaCfgValue: Int,
    val macSysCtrlValue: Int,
    val rxRadioDisabled: Boolean,
    val summaryHeadline: String,
)

data class Mt7601uBbpWcidResult(
    val bbpVersionByte: Int,
    val bbpPollAttempts: Int,
    val bbpModeUsed: String = "serial",
    val fallbackResetUsed: Boolean = false,
    val wcidWordsWritten: Int,
    val keyWordsWritten: Int,
    val wcidAttrWordsWritten: Int,
    val totalWordsWritten: Int,
    val mismatches: List<Mt7601uMacRegMismatch>,
    val countersResetCount: Int,
    val summaryHeadline: String,
)

data class Mt7601uBbpRegMismatch(
    val index: Int,
    val bbpReg: Int,
    val writtenValue: Int,
    val readBackValue: Int,
    val sourceGroup: String,
)

data class Mt7601uBbpInitResult(
    val bbpVersionByte: Int,
    val commonCount: Int,
    val chipCount: Int,
    val registersWritten: Int,
    val mismatches: List<Mt7601uBbpRegMismatch>,
    val macSysCtrlValue: Int,
    val summaryHeadline: String,
)

data class Mt7601uRfRegMismatch(
    val index: Int,
    val bank: Int,
    val rfReg: Int,
    val writtenValue: Int,
    val readBackValue: Int,
    val sourceGroup: String,
)

data class Mt7601uRfInitResult(
    val rfFreqOff: Int,
    val rfFreqOffFromEeprom: Boolean,
    val centralCount: Int,
    val channelCount: Int,
    val vgaCount: Int,
    val registersWritten: Int,
    val mismatches: List<Mt7601uRfRegMismatch>,
    val bbpVersionByte: Int,
    val macSysCtrlValue: Int,
    val summaryHeadline: String,
)

data class Mt7601uCalEepromParams(
    val nicConf1: Int,
    val hasTssi: Boolean,
    val tssiEnabled: Boolean,
    val refTemp: Int,
    val lnaGain: Int,
    val rssiOffset0: Int,
    val rssiOffset1: Int,
    val tssiSlope: Int,
    val tssiTx0DeltaOffset: Int,
    val tssiOffset0: Int,
    val tssiOffset1: Int,
    val tssiOffset2: Int,
)

data class Mt7601uCalItemLog(
    val id: String,
    val description: String,
    val status: String,
    val elapsedMs: Long? = null,
    val seq: Int? = null,
)

data class Mt7601uCalResult(
    val itemsDone: Int,
    val totalActiveItems: Int,
    val skippedItems: List<String>,
    val eepromParams: Mt7601uCalEepromParams,
    val rawTemp: Int,
    val currTemp: Int,
    val dpdTemp: Int,
    val tssiRes: List<Int>,
    val tssiInitDb: Int,
    val tssiInitHvgaDb: Int,
    val initialTssiOffset: Int,
    val tempModeLabel: String,
    val bbpVersionByte: Int,
    val macSysCtrlValue: Int,
    val itemLogs: List<Mt7601uCalItemLog>,
    val summaryHeadline: String,
)

data class Mt7601uRxdcCallDetail(
    val itemTag: String,
    val pollsUsed: Int,
    val converged: Boolean,
    val finalBbp159: Int?,
    val macSysCtrlBefore: Int,
    val macSysCtrlRestored: Int?,
    val elapsedMs: Long,
)

data class Mt7601uRxdcCalResult(
    val callsRan: List<String>,
    val callE: Mt7601uRxdcCallDetail?,
    val callK: Mt7601uRxdcCallDetail?,
    val itemsDone: Int,
    val totalItems: Int,
    val currTemp: Int,
    val bbpVersionByte: Int,
    val macSysCtrlFinal: Int,
    val summaryHeadline: String,
)

sealed interface SwitchPhase {
    data object Idle : SwitchPhase
    data object RequestingPermission : SwitchPhase
    data object Switching : SwitchPhase
    data object AwaitingReenumeration : SwitchPhase
    data class SwitchedToWifi(val device: UsbDeviceSummary) : SwitchPhase
    data class InspectingMt7601u(val device: UsbDeviceSummary) : SwitchPhase
    data class Mt7601uInspected(
        val device: UsbDeviceSummary,
        val result: Mt7601uProbeResult,
    ) : SwitchPhase
    data class UploadingFirmware(val device: UsbDeviceSummary) : SwitchPhase
    data class FirmwareLoaded(
        val device: UsbDeviceSummary,
        val running: Boolean,
        val comReg0Value: Int?,
    ) : SwitchPhase
    data class ReadingEeprom(val device: UsbDeviceSummary) : SwitchPhase
    data class EepromRead(
        val device: UsbDeviceSummary,
        val result: Mt7601uEepromResult,
    ) : SwitchPhase
    data class TestingMcu(val device: UsbDeviceSummary) : SwitchPhase
    data class McuTested(
        val device: UsbDeviceSummary,
        val result: Mt7601uMcuTestResult,
    ) : SwitchPhase
    data class InitializingMac(val device: UsbDeviceSummary) : SwitchPhase
    data class MacInitialized(
        val device: UsbDeviceSummary,
        val result: Mt7601uMacInitResult,
    ) : SwitchPhase
    data class CheckingBbpWcid(val device: UsbDeviceSummary) : SwitchPhase
    data class BbpWcidInitialized(
        val device: UsbDeviceSummary,
        val result: Mt7601uBbpWcidResult,
    ) : SwitchPhase
    data class InitializingBbp(val device: UsbDeviceSummary) : SwitchPhase
    data class BbpInitialized(
        val device: UsbDeviceSummary,
        val result: Mt7601uBbpInitResult,
    ) : SwitchPhase
    data class InitializingRf(val device: UsbDeviceSummary) : SwitchPhase
    data class RfInitialized(
        val device: UsbDeviceSummary,
        val result: Mt7601uRfInitResult,
    ) : SwitchPhase
    data class Calibrating(val device: UsbDeviceSummary) : SwitchPhase
    data class Calibrated(
        val device: UsbDeviceSummary,
        val result: Mt7601uCalResult,
    ) : SwitchPhase
    data class RunningRxdcCal(val device: UsbDeviceSummary) : SwitchPhase
    data class RxdcCalibrated(
        val device: UsbDeviceSummary,
        val result: Mt7601uRxdcCalResult,
    ) : SwitchPhase
    data class Failed(val message: String, val detail: String? = null) : SwitchPhase
}

enum class StepRunStatus {
    PENDING,
    RUNNING,
    PASS,
    FAIL,
    SKIPPED,
}

data class RunAllState(
    val isRunning: Boolean = false,
    val currentStep: Int? = null,
    val stepStatuses: List<StepRunStatus> = List(11) { StepRunStatus.PENDING },
    val failedStep: Int? = null,
    val failedStepName: String? = null,
    val failedSummary5Lines: String? = null,
    val completed: Boolean = false,
    val allPassed: Boolean = false,
    val macAddress: String? = null,
    val bbpR0Byte: Int? = null,
    val bbpModeUsed: String? = null,
    val bbpRegsWritten: Int? = null,
    val bbpMismatchesCount: Int? = null,
    val rfRegsWritten: Int? = null,
    val rfMismatchesCount: Int? = null,
    val rfFreqOff: Int? = null,
    val calItemsDone: Int? = null,
    val calTemp: Int? = null,
    val rxdcCallsRan: Int? = null,
    val rxdcPollsE: Int? = null,
    val rxdcPollsK: Int? = null,
)

data class UsbSwitcherUiState(
    val isUsbHostSupported: Boolean = true,
    val connectedDevices: List<UsbDeviceSummary> = emptyList(),
    val targetMassStorageDevice: UsbDeviceSummary? = null,
    val targetWifiDevice: UsbDeviceSummary? = null,
    val mt7601uProbeResult: Mt7601uProbeResult? = null,
    val mt7601uEepromResult: Mt7601uEepromResult? = null,
    val isReadingEeprom: Boolean = false,
    val eepromStatusNote: String? = null,
    val mt7601uMcuTestResult: Mt7601uMcuTestResult? = null,
    val isTestingMcu: Boolean = false,
    val mcuStatusNote: String? = null,
    val mt7601uMacInitResult: Mt7601uMacInitResult? = null,
    val isInitializingMac: Boolean = false,
    val macInitStatusNote: String? = null,
    val mt7601uBbpWcidResult: Mt7601uBbpWcidResult? = null,
    val isCheckingBbpWcid: Boolean = false,
    val bbpWcidStatusNote: String? = null,
    val mt7601uBbpInitResult: Mt7601uBbpInitResult? = null,
    val isInitializingBbp: Boolean = false,
    val bbpInitStatusNote: String? = null,
    val mt7601uRfInitResult: Mt7601uRfInitResult? = null,
    val isInitializingRf: Boolean = false,
    val rfInitStatusNote: String? = null,
    val mt7601uCalResult: Mt7601uCalResult? = null,
    val isCalibrating: Boolean = false,
    val calStatusNote: String? = null,
    val mt7601uRxdcCalResult: Mt7601uRxdcCalResult? = null,
    val isRunningRxdcCal: Boolean = false,
    val rxdcCalStatusNote: String? = null,
    val rxdcCalRestoreFailed: Boolean = false,
    val runAllState: RunAllState = RunAllState(),
    val lastDetachedVidPid: String? = null,
    val lastAttachedVidPid: String? = null,
    val phase: SwitchPhase = SwitchPhase.Idle,
    val showAlternateComposer: Boolean = false,
    val selectedPresetId: String = "standard_eject",
    val customHexInput: String = "",
    val secondaryHexInput: String? = null,
    val firmwareState: FirmwareUiState = FirmwareUiState(),
    val updateState: UpdateUiState = UpdateUiState(),
    val logs: List<LogEntry> = emptyList(),
)
