package com.example.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.util.Locale

enum class ChipDriverSupportLevel(val badgeLabel: String) {
    FULL("Supported (Full Driver)"),
    STAGE1_STUB("Stage-1 Stub Only"),
    UNSUPPORTED("Not Yet Supported"),
}

data class ChipDriverCapabilities(
    val supportsModeSwitch: Boolean,
    val supportsStage1Probe: Boolean,
    val supportsScan: Boolean,
    val supportsConnect: Boolean,
    val supportsDataTxRx: Boolean,
)

data class ChipFirmwareSpec(
    val requiredFilename: String,
    val isBundledInApk: Boolean,
    val licenseFilename: String? = null,
    // Architecture hook for future GitHub-hosted chip manifests / firmware metadata (not auto-fetched yet)
    val futureRemoteManifestUrl: String? = null,
    val remoteManifestEnabled: Boolean = false,
)

data class ChipDriverDescriptor(
    val driverId: String,
    val chipName: String,
    val driverFamily: String,
    val supportedVidPids: Set<String>,
    val expectedEndpointsSummary: String,
    val supportLevel: ChipDriverSupportLevel,
    val capabilities: ChipDriverCapabilities,
    val firmwareSpec: ChipFirmwareSpec,
)

data class ChipStage1Info(
    val vidPid: String,
    val chipName: String,
    val driverId: String,
    val endpointsMatched: Boolean,
    val endpointsNote: String,
    val registerSummary: String,
    val macAddress: String?,
    val firmwareNote: String,
    val stage1LimitationNote: String,
)

sealed interface ChipStage1Result {
    data class Success(val info: ChipStage1Info) : ChipStage1Result
    data class PermissionRequired(val vidPid: String, val chipName: String, val note: String) : ChipStage1Result
    data class Failure(
        val vidPid: String,
        val errorText: String,
        val failureReport: FailureDiagnosticsReport,
    ) : ChipStage1Result
}

data class DeviceDriverAssessment(
    val vidPid: String,
    val matchedDriver: WifiChipDriver?,
    val knownChip: KnownWifiChipEntry?,
    val supportLevel: ChipDriverSupportLevel,
    val supportLabel: String,
    val stage1Result: ChipStage1Result?,
    val unsupportedSteps: List<String>,
    val remoteManifestHookSummary: String,
)

interface WifiChipDriver {
    val descriptor: ChipDriverDescriptor

    fun matches(vendorId: Int, productId: Int): Boolean {
        val id = DongleChipCatalog.formatVidPid(vendorId, productId)
        return descriptor.supportedVidPids.contains(id)
    }

    fun probeStage1(
        usbManager: UsbManager?,
        device: UsbDevice?,
        summary: UsbDeviceSummary,
        recentLogs: List<LogEntry> = emptyList(),
    ): ChipStage1Result
}

/**
 * Wraps the existing MediaTek MT7601U driver without changing any working MT7601U
 * mode-switch, firmware load, auth/assoc, WPA2, reconnect, or VPN TX/RX logic.
 */
object Mt7601uChipDriver : WifiChipDriver {
    override val descriptor = ChipDriverDescriptor(
        driverId = "mt7601u_userspace",
        chipName = "MediaTek MT7601U",
        driverFamily = "mt7601u",
        supportedVidPids = setOf("148F:7601", "148F:2878"),
        expectedEndpointsSummary = "148F:7601 Bulk IN 0x84 & Bulk OUT 0x08 (512B); 148F:2878 ZeroCD Storage",
        supportLevel = ChipDriverSupportLevel.FULL,
        capabilities = ChipDriverCapabilities(
            supportsModeSwitch = true,
            supportsStage1Probe = true,
            supportsScan = true,
            supportsConnect = true,
            supportsDataTxRx = true,
        ),
        firmwareSpec = ChipFirmwareSpec(
            requiredFilename = "mediatek/mt7601u.bin",
            isBundledInApk = true,
            licenseFilename = "LICENCE.ralink-a-mediatek-company-firmware",
            futureRemoteManifestUrl = "https://raw.githubusercontent.com/tohid2025-cell/Wifi-2.0/main/chip-manifests/mt7601u.json",
            remoteManifestEnabled = false,
        ),
    )

    override fun probeStage1(
        usbManager: UsbManager?,
        device: UsbDevice?,
        summary: UsbDeviceSummary,
        recentLogs: List<LogEntry>,
    ): ChipStage1Result {
        val vidPid = summary.vidPidHex().uppercase(Locale.US)
        if (!summary.hasPermission) {
            return ChipStage1Result.PermissionRequired(
                vidPid = vidPid,
                chipName = descriptor.chipName,
                note = "Grant Android USB permission to inspect $vidPid registers or start MT7601U.",
            )
        }
        val allEps = summary.interfaces.flatMap { it.endpoints }
        val isWifi = vidPid == "148F:7601"
        val epNote = if (isWifi) {
            val has84 = allEps.any { it.address == UsbTargetConstants.EXPECTED_EP_IN_ADDR && it.direction == UsbConstants.USB_DIR_IN }
            val has08 = allEps.any { it.address == UsbTargetConstants.EXPECTED_EP_OUT_ADDR && it.direction == UsbConstants.USB_DIR_OUT }
            if (has84 && has08) {
                "Verified MT7601U Bulk IN 0x84 & Bulk OUT 0x08"
            } else {
                "Found ${allEps.size} endpoint(s) (expected 0x84 IN, 0x08 OUT)"
            }
        } else {
            "ZeroCD Mass Storage mode (148F:2878) — ready to switch to 148F:7601"
        }

        return ChipStage1Result.Success(
            ChipStage1Info(
                vidPid = vidPid,
                chipName = descriptor.chipName,
                driverId = descriptor.driverId,
                endpointsMatched = true,
                endpointsNote = epNote,
                registerSummary = if (isWifi) {
                    "Full MT7601U userspace driver active (read-only Stage-1 passive descriptor check)"
                } else {
                    "BOT SCSI ZeroCD interface ready"
                },
                macAddress = null,
                firmwareNote = "Bundled APK firmware: assets/mt7601u.bin (45,412 B)",
                stage1LimitationNote = "Full Wi-Fi scan, WPA2-PSK, DHCP, and VPN TX/RX supported.",
            ),
        )
    }
}

/**
 * Stage-1 probe stub for Realtek RTL8188FTV / RTL8188FU (0BDA:F179).
 * Identifies endpoints and issues read-only USB vendor control reads (REG_SYS_CFG / REG_CR / REG_MACID),
 * without attempting firmware upload, scan, connect, or TX/RX.
 */
object Rtl8188ftvStubDriver : WifiChipDriver {
    const val VID_PID = "0BDA:F179"
    private const val RTL_USB_VENQT_READ = 0xC0 // DIR_IN | VENDOR | DEVICE
    private const val RTL_USB_REQ_REGISTER = 0x05
    private const val REG_EFUSE_CTRL = 0x0030
    private const val REG_SYS_CFG = 0x00F0
    private const val REG_CR = 0x0100
    private const val REG_MACID = 0x0610
    private const val USB_TIMEOUT_MS = 1000

    override val descriptor = ChipDriverDescriptor(
        driverId = "rtl8188ftv_stage1_stub",
        chipName = "Realtek RTL8188FTV / RTL8188FU",
        driverFamily = "rtl8xxxu / rtl8188fu",
        supportedVidPids = setOf(VID_PID),
        expectedEndpointsSummary = "Interface 0 Vendor-Specific: Bulk IN (0x81) + 2x Bulk OUT (0x02, 0x03)",
        supportLevel = ChipDriverSupportLevel.STAGE1_STUB,
        capabilities = ChipDriverCapabilities(
            supportsModeSwitch = false,
            supportsStage1Probe = true,
            supportsScan = false,
            supportsConnect = false,
            supportsDataTxRx = false,
        ),
        firmwareSpec = ChipFirmwareSpec(
            requiredFilename = "rtlwifi/rtl8188fufw.bin",
            isBundledInApk = false,
            licenseFilename = "LICENCE.rtlwifi_firmware.txt",
            futureRemoteManifestUrl = "https://raw.githubusercontent.com/tohid2025-cell/Wifi-2.0/main/chip-manifests/rtl8188ftv.json",
            remoteManifestEnabled = false,
        ),
    )

    data class EndpointCheck(
        val bulkInCount: Int,
        val bulkOutCount: Int,
        val addressesSummary: String,
        val matchesExpectedLayout: Boolean,
    )

    fun inspectEndpoints(summary: UsbDeviceSummary): EndpointCheck {
        val allEps = summary.interfaces.flatMap { it.endpoints }
        val bulkIns = allEps.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_IN }
        val bulkOuts = allEps.filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK && it.direction == UsbConstants.USB_DIR_OUT }
        val hasClassicAddrs = bulkIns.any { it.address == 0x81 } && bulkOuts.any { it.address == 0x02 }
        val matchesLayout = hasClassicAddrs || (bulkIns.size >= 1 && bulkOuts.size >= 2)
        val addrText = if (allEps.isEmpty()) {
            "none"
        } else {
            allEps.joinToString(", ") { "${it.addressHex()} ${it.directionLabel()} ${it.typeLabel()} ${it.maxPacketSize}B" }
        }
        return EndpointCheck(
            bulkInCount = bulkIns.size,
            bulkOutCount = bulkOuts.size,
            addressesSummary = addrText,
            matchesExpectedLayout = matchesLayout,
        )
    }

    override fun probeStage1(
        usbManager: UsbManager?,
        device: UsbDevice?,
        summary: UsbDeviceSummary,
        recentLogs: List<LogEntry>,
    ): ChipStage1Result {
        val vidPid = summary.vidPidHex().uppercase(Locale.US)
        if (!summary.hasPermission || usbManager == null || device == null) {
            return ChipStage1Result.PermissionRequired(
                vidPid = vidPid,
                chipName = descriptor.chipName,
                note = "USB permission required to run Stage-1 register read on Realtek $vidPid.",
            )
        }

        val connection = try {
            usbManager.openDevice(device)
        } catch (e: Exception) {
            val errMsg = "Failed to open USB device $vidPid: ${e.message ?: e::class.java.simpleName}"
            return ChipStage1Result.Failure(
                vidPid = vidPid,
                errorText = errMsg,
                failureReport = FailureDiagnosticsEngine.analyze(
                    FailureDiagnosticInput(
                        failingItem = "USB Driver Stage-1 ($vidPid)",
                        errorText = errMsg,
                        recentLogs = recentLogs,
                        domain = DiagnosticDomain.USB_STAGE1,
                    ),
                ),
            )
        }

        if (connection == null) {
            val errMsg = "UsbManager.openDevice returned null for $vidPid"
            return ChipStage1Result.Failure(
                vidPid = vidPid,
                errorText = errMsg,
                failureReport = FailureDiagnosticsEngine.analyze(
                    FailureDiagnosticInput(
                        failingItem = "USB Driver Stage-1 ($vidPid)",
                        errorText = errMsg,
                        recentLogs = recentLogs,
                        domain = DiagnosticDomain.USB_STAGE1,
                    ),
                ),
            )
        }

        val iface = if (device.interfaceCount > 0) device.getInterface(0) else null
        var claimed = false
        try {
            if (iface != null) {
                claimed = connection.claimInterface(iface, true)
                if (!claimed) {
                    val errMsg = "Could not claim interface 0 on $vidPid"
                    return ChipStage1Result.Failure(
                        vidPid = vidPid,
                        errorText = errMsg,
                        failureReport = FailureDiagnosticsEngine.analyze(
                            FailureDiagnosticInput(
                                failingItem = "USB Driver Stage-1 ($vidPid)",
                                errorText = errMsg,
                                recentLogs = recentLogs,
                                domain = DiagnosticDomain.USB_STAGE1,
                            ),
                        ),
                    )
                }
            }

            return probeStage1WithTransport(
                summary = summary,
                recentLogs = recentLogs,
                readVendorBytes = { regAddr, len ->
                    val buf = ByteArray(len)
                    val ret = connection.controlTransfer(
                        RTL_USB_VENQT_READ,
                        RTL_USB_REQ_REGISTER,
                        regAddr,
                        0,
                        buf,
                        buf.size,
                        USB_TIMEOUT_MS,
                    )
                    if (ret == len) Result.success(buf) else Result.failure(IllegalStateException("controlTransfer IN reg=0x%04X returned $ret (expected $len)".format(Locale.US, regAddr)))
                },
            )
        } finally {
            if (claimed && iface != null) {
                runCatching { connection.releaseInterface(iface) }
            }
            runCatching { connection.close() }
        }
    }

    internal fun probeStage1WithTransport(
        summary: UsbDeviceSummary,
        recentLogs: List<LogEntry> = emptyList(),
        readVendorBytes: (regAddr: Int, len: Int) -> Result<ByteArray>,
    ): ChipStage1Result {
        val vidPid = summary.vidPidHex().uppercase(Locale.US)
        val epCheck = inspectEndpoints(summary)

        val sysCfgResult = readVendorBytes(REG_SYS_CFG, 4)
        val sysCfgBytes = sysCfgResult.getOrElse { err ->
            val errMsg = "RTL8188FTV Stage-1 controlTransfer failed: ${err.message}"
            return ChipStage1Result.Failure(
                vidPid = vidPid,
                errorText = errMsg,
                failureReport = FailureDiagnosticsEngine.analyze(
                    FailureDiagnosticInput(
                        failingItem = "USB Driver Stage-1 ($vidPid)",
                        errorText = errMsg,
                        recentLogs = recentLogs,
                        domain = DiagnosticDomain.USB_STAGE1,
                    ),
                ),
            )
        }
        val sysCfgVal = parseLe32(sysCfgBytes)
        val chipRev = (sysCfgVal ushr 12) and 0x0F
        val crVal = readVendorBytes(REG_CR, 4).getOrNull()?.let { parseLe32(it) }
        val efuseCtrlVal = readVendorBytes(REG_EFUSE_CTRL, 4).getOrNull()?.let { parseLe32(it) }
        val macBytes = readVendorBytes(REG_MACID, 6).getOrNull()
        val macText = macBytes
            ?.takeIf { bytes -> bytes.any { it != 0.toByte() } }
            ?.joinToString(":") { "%02X".format(Locale.US, it.toInt() and 0xFF) }

        val regSummary = buildString {
            append("REG_SYS_CFG(0x00F0)=0x%08X (rev=%d)".format(Locale.US, sysCfgVal, chipRev))
            if (crVal != null) {
                append(" · REG_CR(0x0100)=0x%08X".format(Locale.US, crVal))
            }
            if (efuseCtrlVal != null) {
                append(" · REG_EFUSE_CTRL(0x0030)=0x%08X".format(Locale.US, efuseCtrlVal))
            }
        }

        val epNote = if (epCheck.matchesExpectedLayout) {
            "Matched Realtek bulk layout (${epCheck.bulkInCount} IN, ${epCheck.bulkOutCount} OUT): ${epCheck.addressesSummary}"
        } else {
            "Endpoint layout differs from standard 1x IN / 2x OUT (${epCheck.bulkInCount} IN, ${epCheck.bulkOutCount} OUT): ${epCheck.addressesSummary}"
        }

        return ChipStage1Result.Success(
            ChipStage1Info(
                vidPid = vidPid,
                chipName = descriptor.chipName,
                driverId = descriptor.driverId,
                endpointsMatched = epCheck.matchesExpectedLayout,
                endpointsNote = epNote,
                registerSummary = regSummary,
                macAddress = macText,
                firmwareNote = "Requires ${descriptor.firmwareSpec.requiredFilename} (not yet bundled or uploaded in Stage-1)",
                stage1LimitationNote = "Stage-1 identification complete only; firmware load, Wi-Fi scan, connect, and TX/RX are disabled until Stage-2/3 driver support is added.",
            ),
        )
    }

    private fun parseLe32(b: ByteArray): Int {
        if (b.size < 4) return 0
        return (b[0].toInt() and 0xFF) or
            ((b[1].toInt() and 0xFF) shl 8) or
            ((b[2].toInt() and 0xFF) shl 16) or
            ((b[3].toInt() and 0xFF) shl 24)
    }
}

/**
 * Central registry for USB Wi-Fi chip drivers.
 * Adding a new chip requires only implementing [WifiChipDriver] and appending it to [drivers].
 */
object ChipDriverRegistry {

    val drivers: List<WifiChipDriver> = listOf(
        Mt7601uChipDriver,
        Rtl8188ftvStubDriver,
    )

    fun findDriver(vendorId: Int, productId: Int): WifiChipDriver? =
        drivers.firstOrNull { it.matches(vendorId, productId) }

    fun findDriver(vidPid: String): WifiChipDriver? {
        val parts = vidPid.trim().split(":")
        if (parts.size != 2) return null
        val vid = parts[0].toIntOrNull(16) ?: return null
        val pid = parts[1].toIntOrNull(16) ?: return null
        return findDriver(vid, pid)
    }

    fun buildUnsupportedSteps(
        summary: UsbDeviceSummary,
        knownChip: KnownWifiChipEntry?,
        matchedDriver: WifiChipDriver?,
        onlineState: OnlineLookupState?,
    ): List<String> {
        val vidPid = summary.vidPidHex().uppercase(Locale.US)
        val guidance = DongleChipCatalog.buildUnsupportedGuidance(
            vidPid = vidPid,
            builtInChip = knownChip,
            onlineState = onlineState,
            productName = summary.productName,
            manufacturerName = summary.manufacturerName,
        )
        return buildList {
            add("1. USB Identity & Driver Family: ${guidance.chipAndDriverFamily}")
            if (matchedDriver != null && matchedDriver.descriptor.supportLevel == ChipDriverSupportLevel.STAGE1_STUB) {
                add("2. Current Driver Stage: Stage-1 USB identification stub loaded (${matchedDriver.descriptor.expectedEndpointsSummary}).")
                add("3. Required Firmware: ${matchedDriver.descriptor.firmwareSpec.requiredFilename} (${guidance.firmwareFileAndSource})")
                add("4. Next Development Steps: Implement MCU/8051 firmware uploader, MAC/BBP/RF bring-up, 802.11 TX/RX descriptor framing (${guidance.referenceLinuxDriver}), and VPN/key engine.")
            } else {
                add("2. Required Firmware: ${guidance.firmwareFileAndSource}")
                add("3. Reference Linux Driver to Port: ${guidance.referenceLinuxDriver}")
                add("4. Add Driver Class: Implement WifiChipDriver for $vidPid (${summary.totalEndpointCount} USB endpoints) and register it in ChipDriverRegistry.drivers.")
            }
        }
    }

    fun assessDevice(
        usbManager: UsbManager?,
        device: UsbDevice?,
        summary: UsbDeviceSummary,
        onlineState: OnlineLookupState? = null,
        recentLogs: List<LogEntry> = emptyList(),
    ): DeviceDriverAssessment {
        val vidPid = summary.vidPidHex().uppercase(Locale.US)
        val driver = findDriver(summary.vendorId, summary.productId)
        val knownChip = DongleChipCatalog.lookupBuiltInChip(summary.vendorId, summary.productId)

        val supportLevel = when {
            driver != null -> driver.descriptor.supportLevel
            knownChip?.isSupportedByApp == true -> ChipDriverSupportLevel.FULL
            else -> ChipDriverSupportLevel.UNSUPPORTED
        }

        val stage1Result = driver?.probeStage1(
            usbManager = usbManager,
            device = device,
            summary = summary,
            recentLogs = recentLogs,
        )

        val unsupportedSteps = if (supportLevel == ChipDriverSupportLevel.FULL) {
            emptyList()
        } else {
            buildUnsupportedSteps(
                summary = summary,
                knownChip = knownChip,
                matchedDriver = driver,
                onlineState = onlineState,
            )
        }

        val manifestUrl = driver?.descriptor?.firmwareSpec?.futureRemoteManifestUrl
        val manifestHookSummary = if (manifestUrl != null) {
            "GitHub chip manifest hook configured (remote fetch disabled by default): $manifestUrl"
        } else {
            "Future GitHub chip manifest/firmware hook supported via WifiChipDriver.firmwareSpec (offline by default)."
        }

        return DeviceDriverAssessment(
            vidPid = vidPid,
            matchedDriver = driver,
            knownChip = knownChip,
            supportLevel = supportLevel,
            supportLabel = supportLevel.badgeLabel,
            stage1Result = stage1Result,
            unsupportedSteps = unsupportedSteps,
            remoteManifestHookSummary = manifestHookSummary,
        )
    }
}
