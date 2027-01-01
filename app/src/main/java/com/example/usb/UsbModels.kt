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
    val deviceClass: Int = 0,
    val deviceSubclass: Int = 0,
    val deviceProtocol: Int = 0,
    val usbVersion: String? = null,
) {
    fun vidPidHex(): String = "%04X:%04X".format(vendorId, productId)
    val totalEndpointCount: Int
        get() = interfaces.sumOf { it.endpoints.size }
    val isMassStorageTarget: Boolean
        get() = vendorId == UsbTargetConstants.TARGET_VID &&
            productId == UsbTargetConstants.TARGET_MASS_STORAGE_PID
    val isWifiTarget: Boolean
        get() = vendorId == UsbTargetConstants.TARGET_VID &&
            productId == UsbTargetConstants.TARGET_WIFI_PID

    fun usbClassDescription(): String =
        DongleChipCatalog.formatDeviceClass(deviceClass, deviceSubclass, deviceProtocol, interfaces)

    fun usbSpeedDescription(): String =
        DongleChipCatalog.inferUsbSpeed(usbVersion, interfaces)

    fun isUnknownToBuiltInCatalog(): Boolean =
        DongleChipCatalog.lookupBuiltInChip(vendorId, productId) == null
}

/**
 * Cleans USB product/manufacturer descriptors from broken devices (e.g. 148F:2878 returning
 * garbled UTF-16LE glyphs such as Cyrillic 'Љ' U+0409 or replacement chars).
 */
fun sanitizeUsbDescriptorText(raw: String?): String? {
    if (raw.isNullOrBlank()) return null
    val trimmed = raw.trim()
    if (trimmed.any { it == '\uFFFD' || it.code > 0x00FF }) {
        return null
    }
    val asciiOnly = buildString(trimmed.length) {
        for (ch in trimmed) {
            if (ch.code in 0x20..0x7E) append(ch)
        }
    }.replace(Regex("\\s+"), " ").trim()
    return asciiOnly.takeIf { it.length >= 2 }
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
    val bundledLicenseText: String = "",
    val isBundled: Boolean = false,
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

data class Mt7601uPassiveScanNetwork(
    val ssid: String,
    val bssid: String,
    val channel: Int,
    val rssiDbm: Int,
    val beaconCount: Int = 1,
    val isSecured: Boolean = true,
    val wpsEnabled: Boolean = false,
) {
    fun formattedLine(): String =
        "$ssid | $bssid | ch $channel | $rssiDbm dBm"
}

data class Mt7601uChannelFrameCount(
    val channel: Int,
    val frames: Int,
    val beacons: Int,
    val dwellMs: Long,
)

data class Mt7601uPassiveScanResult(
    val channelsScanned: List<Int>,
    val channelStats: List<Mt7601uChannelFrameCount>,
    val totalFrames: Int,
    val totalBeacons: Int,
    val networks: List<Mt7601uPassiveScanNetwork>,
    val firstFrameHex64: String?,
    val elapsedMs: Long,
    val macSysCtrlFinal: Int,
    val rxFilterValue: Int,
    val bbpVersionByte: Int,
    val summaryHeadline: String,
    val failed: Boolean = false,
    val failureReason: String? = null,
    val detachWarning: String? = null,
)

data class Mt7601uActiveScanResponder(
    val ssid: String,
    val bssid: String,
    val channel: Int,
    val rssiDbm: Int,
    val responseCount: Int = 1,
    val isSecured: Boolean = true,
    val wpsEnabled: Boolean = false,
) {
    fun formattedLine(): String =
        "$ssid | $bssid | ch $channel | $rssiDbm dBm"
}

data class Mt7601uActiveScanChannelStat(
    val channel: Int,
    val probesSent: Int,
    val probeResponses: Int,
    val totalFrames: Int,
    val dwellMs: Long,
)

data class Mt7601uActiveScanResult(
    val channelsScanned: List<Int>,
    val channelStats: List<Mt7601uActiveScanChannelStat>,
    val txEndpointAddress: Int,
    val probesSentTotal: Int,
    val totalFrames: Int,
    val totalResponses: Int,
    val responders: List<Mt7601uActiveScanResponder>,
    val firstFrameHex64: String?,
    val elapsedMs: Long,
    val macSysCtrlFinal: Int,
    val rxFilterValue: Int,
    val autoRspCfgSaved: Int?,
    val bbpVersionByte: Int,
    val chanPowerApplied: String,
    val summaryHeadline: String,
    val failed: Boolean = false,
    val failureReason: String? = null,
    val detachWarning: String? = null,
)

data class Mt7601uTxStatEntry(
    val raw: Int,
    val pktId: Int,
    val success: Boolean,
    val ackReq: Boolean,
    val wcid: Int,
    val rate: Int,
) {
    fun formattedShort(): String =
        "id=%d ok=%s ack=%s wcid=%d r=0x%04X".format(pktId, if (success) 1 else 0, if (ackReq) 1 else 0, wcid, rate)
}

data class Mt7601uSeenAp(
    val ssid: String,
    val bssid: String,
    val channel: Int,
    val rssiDbm: Int,
) {
    fun formattedQuotedLine(): String =
        "\"$ssid\" | $bssid | ch $channel | $rssiDbm dBm"
}

data class Mt7601uOpenAuthAssocResult(
    val targetSsid: String,
    val apFound: Boolean,
    val apBssid: String?,
    val apChannel: Int?,
    val apRssiDbm: Int?,
    val apCapInfo: Int?,
    val authTries: Int,
    val authStatusCode: Int?,
    val assocTries: Int,
    val assocStatusCode: Int?,
    val assocAid: Int?,
    val deauthSent: Boolean,
    val txStatEntries: List<Mt7601uTxStatEntry>,
    val unexpectedResponseHex64: String?,
    val unexpectedResponseLabel: String?,
    val macSysCtrlFinal: Int,
    val elapsedMs: Long,
    val bbpVersionByte: Int,
    val summaryHeadline: String,
    val failed: Boolean = false,
    val failureReason: String? = null,
    val seenAps: List<Mt7601uSeenAp> = emptyList(),
)

data class Mt7601uWpa2HandshakeResult(
    val targetSsid: String,
    val apFound: Boolean,
    val apBssid: String?,
    val apChannel: Int?,
    val apRssiDbm: Int?,
    val apCapInfo: Int?,
    val rsnCheckPassed: Boolean,
    val rsnSummary: String?,
    val authTries: Int,
    val authStatusCode: Int?,
    val assocTries: Int,
    val assocStatusCode: Int?,
    val assocAid: Int?,
    val m1Received: Boolean,
    val m1Summary: String?,
    val m2Tries: Int,
    val m2Sent: Boolean,
    val m2Acked: Boolean,
    val m3Received: Boolean,
    val m3Summary: String?,
    val m3MicStatus: String, // "OK", "FAIL", or "N/A"
    val deauthSent: Boolean,
    val txStatEntries: List<Mt7601uTxStatEntry>,
    val unexpectedResponseHex64: String?,
    val unexpectedResponseLabel: String?,
    val macSysCtrlFinal: Int,
    val elapsedMs: Long,
    val bbpVersionByte: Int,
    val summaryHeadline: String,
    val failed: Boolean = false,
    val failureReason: String? = null,
    val seenAps: List<Mt7601uSeenAp> = emptyList(),
)

data class Mt7601uWpa2CompleteResult(
    val targetSsid: String,
    val routerIp: String,
    val clientIp: String = "",
    val apFound: Boolean,
    val apBssid: String?,
    val apChannel: Int?,
    val apRssiDbm: Int?,
    val authStatusCode: Int?,
    val assocStatusCode: Int?,
    val assocAid: Int?,
    val m3MicOk: Boolean,
    val m4Sent: Boolean,
    val m4Acked: Boolean,
    val ptkInstalled: Boolean,
    val gtkInstalled: Boolean,
    val gtkKeyId: Int?,
    val gtkCipherLabel: String?,
    val wcidAttr1ReadBack: String? = null,
    val skeyModeReadBack: String? = null,
    val groupM1Received: Boolean,
    val groupM2Sent: Boolean,
    val arpSentCount: Int,
    val arpReplied: Boolean,
    val arpReplyType: String?, // "unicast (pairwise)" or "broadcast (group)" or null
    val arpOutcomeCategory: String = "",
    val firstArpTxDump: String? = null,
    val arpPhaseTotalRxFrames: Int = 0,
    val arpPhaseDataFrames: Int = 0,
    val arpPhaseProtectedDataFrames: Int = 0,
    val arpDataHeaderHexList: List<String> = emptyList(),
    val rxFlagLogs: List<String>,
    val keysWiped: Boolean,
    val deauthSent: Boolean,
    val txStatEntries: List<Mt7601uTxStatEntry>,
    val macSysCtrlFinal: Int,
    val elapsedMs: Long,
    val bbpVersionByte: Int,
    val summaryHeadline: String,
    val failed: Boolean = false,
    val failureReason: String? = null,
    val seenAps: List<Mt7601uSeenAp> = emptyList(),
)

data class Mt7601uDhcpResult(
    val targetSsid: String,
    val apFound: Boolean,
    val apBssid: String?,
    val apChannel: Int?,
    val apRssiDbm: Int?,
    val authStatusCode: Int?,
    val assocStatusCode: Int?,
    val assocAid: Int?,
    val m3MicOk: Boolean,
    val m4Sent: Boolean,
    val m4Acked: Boolean,
    val ptkInstalled: Boolean,
    val gtkInstalled: Boolean,
    val gtkKeyId: Int?,
    val gtkCipherLabel: String?,
    val groupM1Received: Boolean,
    val groupM2Sent: Boolean,
    val xidHex: String,
    val discoverSentCount: Int,
    val offerReceived: Boolean,
    val offerTransportType: String?,
    val outcomeCategory: String,
    val offeredIp: String?,
    val serverId: String?,
    val subnetMask: String?,
    val routerIp: String?,
    val dnsServers: String?,
    val leaseTimeSec: Long?,
    val totalRxFrames: Int,
    val dataFrames: Int,
    val protectedDataFrames: Int,
    val decryptCount: Int,
    val icvErrCount: Int,
    val micErrCount: Int,
    val rxFlagLogs: List<String>,
    val keysWiped: Boolean,
    val deauthSent: Boolean,
    val txStatEntries: List<Mt7601uTxStatEntry>,
    val macSysCtrlFinal: Int,
    val elapsedMs: Long,
    val bbpVersionByte: Int,
    val summaryHeadline: String,
    val failed: Boolean = false,
    val failureReason: String? = null,
    val seenAps: List<Mt7601uSeenAp> = emptyList(),
)

data class Mt7601uDhcpPingResult(
    val targetSsid: String,
    val apFound: Boolean,
    val apBssid: String?,
    val apChannel: Int?,
    val apRssiDbm: Int?,
    val authStatusCode: Int?,
    val assocStatusCode: Int?,
    val assocAid: Int?,
    val m3MicOk: Boolean,
    val m4Sent: Boolean,
    val m4Acked: Boolean,
    val ptkInstalled: Boolean,
    val gtkInstalled: Boolean,
    val gtkKeyId: Int?,
    val gtkCipherLabel: String?,
    val groupM1Received: Boolean,
    val groupM2Sent: Boolean,
    val xidHex: String,
    val discoverSentCount: Int,
    val offerReceived: Boolean,
    val offeredIp: String?,
    val requestSentCount: Int,
    val dhcpAcked: Boolean,
    val dhcpNakReceived: Boolean,
    val nakMessage: String?,
    val leasedIp: String?,
    val serverId: String?,
    val subnetMask: String?,
    val routerIp: String?,
    val dnsServers: String?,
    val leaseTimeSec: Long?,
    val routerArpSentCount: Int,
    val routerMac: String?,
    val routerPingSent: Int,
    val routerPingReplies: Int,
    val routerPingRttsMs: List<Double>,
    val publicPingSent: Int,
    val publicPingReplies: Int,
    val publicPingRttsMs: List<Double>,
    val publicPingStatusNote: String?,
    val txDataFramesSent: Int,
    val maxTxDataFramesCap: Int,
    val dhcpReleaseSent: Boolean,
    val totalRxFrames: Int,
    val dataFrames: Int,
    val protectedDataFrames: Int,
    val decryptCount: Int,
    val icvErrCount: Int,
    val micErrCount: Int,
    val rxFlagLogs: List<String>,
    val keysWiped: Boolean,
    val deauthSent: Boolean,
    val txStatEntries: List<Mt7601uTxStatEntry>,
    val macSysCtrlFinal: Int,
    val elapsedMs: Long,
    val bbpVersionByte: Int,
    val summaryHeadline: String,
    val failed: Boolean = false,
    val failureReason: String? = null,
    val seenAps: List<Mt7601uSeenAp> = emptyList(),
)

enum class SessionConnectionState {
    IDLE,
    CONNECTING,
    CONNECTED,
    RECONNECTING,
    DISCONNECTING,
}

data class Mt7601uSessionSnapshot(
    val state: SessionConnectionState = SessionConnectionState.IDLE,
    val statusText: String = "Idle",
    val ssid: String? = null,
    val apBssid: String? = null,
    val channel: Int? = null,
    val apRssiDbm: Int? = null,
    val leasedIp: String? = null,
    val subnetMask: String? = null,
    val routerIp: String? = null,
    val dnsServers: String? = null,
    val currentTxRateMbps: Int? = null,
    val currentPhyMode: String? = null,
    val activeRateCtlHex: String? = null,
    val rateFallbackReason: String? = null,
    val htTag45Sent: Boolean? = null,
    val apHtSummary: String? = null,
    val assocStatusText: String? = null,
    val htRatesEnabledRuntime: Boolean? = null,
    val perRateTxStats: String? = null,
    val uptimeSec: Long = 0L,
    val keepalivesSent: Int = 0,
    val groupRekeysHandled: Int = 0,
    val groupFramesDecryptedOk: Int = 0,
    val dhcpRenewalsCompleted: Int = 0,
    val arpRepliesSent: Int = 0,
    val rxDropCount: Int = 0,
    val rxErrorCount: Int = 0,
    val reconnectCount: Int = 0,
    val linkStayedUp60s: Boolean = false,
    val macSysCtrlVerifiedZero: Boolean? = null,
    val restoreFailed: Boolean = false,
)

data class Mt7601uSessionResult(
    val targetSsid: String,
    val apBssid: String?,
    val apChannel: Int?,
    val apRssiDbm: Int?,
    val leasedIp: String?,
    val subnetMask: String?,
    val routerIp: String?,
    val routerMac: String?,
    val dnsServers: String?,
    val leaseTimeSec: Long?,
    val t1Sec: Long?,
    val linkStayedUp60s: Boolean,
    val uptimeSec: Long,
    val currentTxRateMbps: Int,
    val txRateSummary: String,
    val routerPingSent: Int,
    val routerPingReplies: Int,
    val routerPingRttsMs: List<Double>,
    val publicPingSent: Int,
    val publicPingReplies: Int,
    val publicPingRttsMs: List<Double>,
    val publicPingNote: String?,
    val dnsServerUsed: String?,
    val dnsQueryDomain: String,
    val dnsQueryResult: String,
    val keepalivesSent: Int,
    val groupRekeysHandled: Int,
    val groupFramesDecryptedOk: Int,
    val dhcpRenewalsCompleted: Int,
    val arpRepliesSent: Int,
    val reconnectCount: Int,
    val rxTotalFrames: Int,
    val rxDropCount: Int,
    val rxErrorCount: Int,
    val rxErrorDetails: String,
    val dhcpReleaseSent: Boolean,
    val keysWiped: Boolean,
    val deauthSent: Boolean,
    val macSysCtrlFinal: Int,
    val macSysCtrlVerifiedZero: Boolean,
    val disconnectedReason: String,
    val elapsedMs: Long,
    val summaryHeadline: String,
    val failed: Boolean = false,
    val failureReason: String? = null,
    val dropReason: String? = null,
    val perRateTxStats: String = "none",
)

enum class VpnBridgeState {
    IDLE,
    STARTING,
    ACTIVE,
    FAIL_CLOSED,
    STOPPING,
}

data class Mt7601uVpnSnapshot(
    val state: VpnBridgeState = VpnBridgeState.IDLE,
    val statusText: String = "Idle",
    val tunAddress: String? = null,
    val prefixLength: Int? = null,
    val mtu: Int = 1400,
    val txPackets: Long = 0L,
    val txBytes: Long = 0L,
    val rxPackets: Long = 0L,
    val rxBytes: Long = 0L,
    val txDropSessionDown: Long = 0L,
    val txDropIpv6: Long = 0L,
    val txDropOther: Long = 0L,
    val txDropQueueFull: Long = 0L,
    val txDropArpTimeout: Long = 0L,
    val txErrors: Long = 0L,
    val rxDropAmsdu: Long = 0L,
    val rxDropIpv6: Long = 0L,
    val rxDropOther: Long = 0L,
    val rxErrors: Long = 0L,
    val arpCacheEntries: Int = 0,
    val arpRequestsSent: Long = 0L,
    val uptimeSec: Long = 0L,
    val androidVpnConnected: Boolean = false,
    val androidVpnValidated: Boolean = false,
    val androidVpnCapabilitiesSummary: String = "not started",
    val tunOpen: Boolean = false,
)

data class Mt7601uVpnResult(
    val vpnStarted: Boolean,
    val summaryHeadline: String,
    val tunAddress: String?,
    val prefixLength: Int?,
    val mtu: Int,
    val txPackets: Long,
    val txBytes: Long,
    val rxPackets: Long,
    val rxBytes: Long,
    val txDropSessionDown: Long,
    val txDropIpv6: Long,
    val txDropOther: Long,
    val txDropQueueFull: Long,
    val txDropArpTimeout: Long,
    val txErrors: Long,
    val rxDropAmsdu: Long,
    val rxDropIpv6: Long,
    val rxDropOther: Long,
    val rxDropFrameErrors: Long,
    val rxErrors: Long,
    val arpRequestsSent: Long,
    val sessionUptimeSec: Long,
    val vpnUptimeSec: Long,
    val androidVpnConnected: Boolean,
    val androidVpnValidated: Boolean,
    val androidVpnStatus: String,
    val tunClosedFirst: Boolean,
    val sessionCleanDisconnect: Boolean,
    val keysWiped: Boolean,
    val macSysCtrlFinal: Int,
    val macSysCtrlVerifiedZero: Boolean,
    val stopReason: String,
    val failed: Boolean = false,
    val failureReason: String? = null,
)

data class AppTrafficEntry(
    val uid: Int,
    val packageName: String,
    val appName: String,
    val isSelfApp: Boolean = false,
    val canBlock: Boolean = true,
    val isBlocked: Boolean = false,
    val txBytes: Long = 0L,
    val rxBytes: Long = 0L,
    val txBytesPerSec: Long = 0L,
    val rxBytesPerSec: Long = 0L,
    val blockedDrops: Long = 0L,
    val topDomains: List<String> = emptyList(),
) {
    val totalBytes: Long
        get() = txBytes + rxBytes
}

data class AppsTrafficSnapshot(
    val entries: List<AppTrafficEntry> = emptyList(),
    val blockedPackages: Set<String> = emptySet(),
    val totalBlockedDrops: Long = 0L,
    val uidLookupSupported: Boolean = true,
    val vpnActive: Boolean = false,
    val updatedAtMs: Long = 0L,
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
    data class ScanningPassive(val device: UsbDeviceSummary) : SwitchPhase
    data class PassiveScanCompleted(
        val device: UsbDeviceSummary,
        val result: Mt7601uPassiveScanResult,
    ) : SwitchPhase
    data class ScanningActive(val device: UsbDeviceSummary) : SwitchPhase
    data class ActiveScanCompleted(
        val device: UsbDeviceSummary,
        val result: Mt7601uActiveScanResult,
    ) : SwitchPhase
    data class RunningOpenAuthAssoc(val device: UsbDeviceSummary) : SwitchPhase
    data class OpenAuthAssocCompleted(
        val device: UsbDeviceSummary,
        val result: Mt7601uOpenAuthAssocResult,
    ) : SwitchPhase
    data class RunningWpa2Handshake(val device: UsbDeviceSummary) : SwitchPhase
    data class Wpa2HandshakeCompleted(
        val device: UsbDeviceSummary,
        val result: Mt7601uWpa2HandshakeResult,
    ) : SwitchPhase
    data class RunningWpa2Complete(val device: UsbDeviceSummary) : SwitchPhase
    data class Wpa2CompleteCompleted(
        val device: UsbDeviceSummary,
        val result: Mt7601uWpa2CompleteResult,
    ) : SwitchPhase
    data class RunningDhcpDiscover(val device: UsbDeviceSummary) : SwitchPhase
    data class DhcpDiscoverCompleted(
        val device: UsbDeviceSummary,
        val result: Mt7601uDhcpResult,
    ) : SwitchPhase
    data class RunningDhcpPing(val device: UsbDeviceSummary) : SwitchPhase
    data class DhcpPingCompleted(
        val device: UsbDeviceSummary,
        val result: Mt7601uDhcpPingResult,
    ) : SwitchPhase
    data class SessionConnecting(val device: UsbDeviceSummary) : SwitchPhase
    data class SessionConnected(
        val device: UsbDeviceSummary,
        val leasedIp: String?,
        val txRateMbps: Int,
    ) : SwitchPhase
    data class SessionCompleted(
        val device: UsbDeviceSummary?,
        val result: Mt7601uSessionResult,
    ) : SwitchPhase
    data class VpnRunning(
        val device: UsbDeviceSummary,
        val tunAddress: String?,
    ) : SwitchPhase
    data class VpnCompleted(
        val device: UsbDeviceSummary?,
        val result: Mt7601uVpnResult,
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
    val stepStatuses: List<StepRunStatus> = List(14) { StepRunStatus.PENDING },
    val step15bStatus: StepRunStatus? = null,
    val step15bNote: String? = null,
    val step15cStatus: StepRunStatus? = null,
    val step15cNote: String? = null,
    val step16aStatus: StepRunStatus? = null,
    val step16aNote: String? = null,
    val step16bcStatus: StepRunStatus? = null,
    val step16bcNote: String? = null,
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
    val passiveScanNetworksFound: Int? = null,
    val passiveScanFramesTotal: Int? = null,
    val activeScanRespondersFound: Int? = null,
    val activeScanProbesSent: Int? = null,
    val activeScanResponsesReceived: Int? = null,
    val openAuthAssocTargetSummary: String? = null,
    val openAuthStatusCode: Int? = null,
    val openAssocStatusCode: Int? = null,
    val openAssocAid: Int? = null,
    val wpa2M3MicStatus: String? = null,
    val wpa2CompleteSummary: String? = null,
    val dhcpSummary: String? = null,
    val dhcpPingSummary: String? = null,
)

data class ScannedWifiNetwork(
    val ssid: String,
    val bssid: String,
    val channel: Int,
    val rssiDbm: Int,
    val isSecured: Boolean,
    val hasSavedPassword: Boolean = false,
    val wpsEnabled: Boolean = false,
)

sealed interface QuickConnectStatus {
    data object Idle : QuickConnectStatus
    data class Scanning(val detail: String = "Scanning Wi-Fi channels 1..13...") : QuickConnectStatus
    data class Connecting(val detail: String) : QuickConnectStatus
    data class Connected(
        val ssid: String,
        val leasedIp: String?,
        val txRateMbps: Int?,
        val vpnActive: Boolean,
        val txPackets: Long = 0L,
        val rxPackets: Long = 0L,
    ) : QuickConnectStatus
    data class Failed(val reason: String) : QuickConnectStatus
}

enum class StartupStepStatus {
    PENDING,
    RUNNING,
    DONE,
    ERROR,
}

data class StartupInitStep(
    val id: String,
    val title: String,
    val detail: String,
    val status: StartupStepStatus = StartupStepStatus.PENDING,
)

data class StartupInitState(
    val steps: List<StartupInitStep> = emptyList(),
    val completed: Boolean = false,
    val hasError: Boolean = false,
)

data class BringupOverlayState(
    val visible: Boolean = false,
    val title: String = "Initializing USB Adapter",
    val steps: List<StartupInitStep> = emptyList(),
    val completed: Boolean = false,
    val hasError: Boolean = false,
    val errorMessage: String? = null,
    val errorReport: FailureDiagnosticsReport? = null,
    val canRetry: Boolean = false,
)

data class UsbSwitcherUiState(
    val startupInitState: StartupInitState = StartupInitState(),
    val bringupOverlay: BringupOverlayState = BringupOverlayState(),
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
    val mt7601uPassiveScanResult: Mt7601uPassiveScanResult? = null,
    val isRunningPassiveScan: Boolean = false,
    val passiveScanStatusNote: String? = null,
    val passiveScanRestoreFailed: Boolean = false,
    val mt7601uActiveScanResult: Mt7601uActiveScanResult? = null,
    val isRunningActiveScan: Boolean = false,
    val activeScanStatusNote: String? = null,
    val activeScanRestoreFailed: Boolean = false,
    val mt7601uOpenAuthAssocResult: Mt7601uOpenAuthAssocResult? = null,
    val isRunningOpenAuthAssoc: Boolean = false,
    val openAuthAssocTargetSsid: String = Mt7601uMgmtFrames.TARGET_SSID,
    val openAuthAssocStatusNote: String? = null,
    val openAuthAssocRestoreFailed: Boolean = false,
    val wpa2CryptoSelfTestResult: Wpa2CryptoSelfTestResult? = null,
    val wpa2Passphrase: String = "",
    val mt7601uWpa2HandshakeResult: Mt7601uWpa2HandshakeResult? = null,
    val isRunningWpa2Handshake: Boolean = false,
    val wpa2HandshakeStatusNote: String? = null,
    val wpa2HandshakeRestoreFailed: Boolean = false,
    val wpa2RouterIp: String = "192.168.1.1",
    val wpa2ClientIp: String = "192.168.1.250",
    val mt7601uWpa2CompleteResult: Mt7601uWpa2CompleteResult? = null,
    val isRunningWpa2Complete: Boolean = false,
    val wpa2CompleteStatusNote: String? = null,
    val wpa2CompleteRestoreFailed: Boolean = false,
    val mt7601uDhcpResult: Mt7601uDhcpResult? = null,
    val isRunningDhcpDiscover: Boolean = false,
    val dhcpStatusNote: String? = null,
    val dhcpRestoreFailed: Boolean = false,
    val mt7601uDhcpPingResult: Mt7601uDhcpPingResult? = null,
    val isRunningDhcpPing: Boolean = false,
    val dhcpPingStatusNote: String? = null,
    val dhcpPingRestoreFailed: Boolean = false,
    val sessionSnapshot: Mt7601uSessionSnapshot = Mt7601uSessionSnapshot(),
    val mt7601uSessionResult: Mt7601uSessionResult? = null,
    val sessionStatusNote: String? = null,
    val sessionRestoreFailed: Boolean = false,
    val vpnSnapshot: Mt7601uVpnSnapshot = Mt7601uVpnSnapshot(),
    val mt7601uVpnResult: Mt7601uVpnResult? = null,
    val vpnStatusNote: String? = null,
    val appsSnapshot: AppsTrafficSnapshot = AppsTrafficSnapshot(),
    val savePassphraseEncrypted: Boolean = true,
    val hasSavedEncryptedPassphrase: Boolean = false,
    val scannedNetworks: List<ScannedWifiNetwork> = emptyList(),
    val selectedNetworkBssid: String? = null,
    val selectedNetworkIsSecured: Boolean? = null,
    val savedSsids: Set<String> = emptySet(),
    val passwordPromptNetwork: ScannedWifiNetwork? = null,
    val quickConnectStatus: QuickConnectStatus = QuickConnectStatus.Idle,
    val isQuickScanOrConnectRunning: Boolean = false,
    val keepRunningInBackground: Boolean = true,
    val floatingSignalBubbleEnabled: Boolean = false,
    val floatingBubbleSizeDp: Int = FloatingBubblePolicy.DEFAULT_SIZE_DP,
    val floatingBubbleStyle: FloatingBubbleStyle = FloatingBubbleStyle.BARS,
    val floatingBubbleVisibilityMode: FloatingBubbleVisibilityMode = FloatingBubbleVisibilityMode.ONLY_WHEN_DONGLE_CONNECTED,
    val floatingBubbleShowSpeed: Boolean = true,
    val floatingBubbleSpeedMode: FloatingBubbleSpeedMode = FloatingBubbleSpeedMode.DOWNLOAD_ONLY,
    val floatingBubbleSpeedTextSize: FloatingBubbleSpeedTextSize = FloatingBubbleSpeedTextSize.SMALL,
    val dongleMacState: DongleMacUiState = DongleMacUiState(),
    val wpsEnabled: Boolean = false,
    val adapterReadyThisSession: Boolean = false,
    val vpnAppRouting: VpnAppRoutingUiState = VpnAppRoutingUiState(),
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
    val onlineUsbLookupById: Map<String, OnlineLookupState> = emptyMap(),
    val dongleHistory: List<DongleHistoryEntry> = emptyList(),
    val driverAssessmentsByVidPid: Map<String, DeviceDriverAssessment> = emptyMap(),
    val latestFailureReport: FailureDiagnosticsReport? = null,
    val lastExitNotice: ExitReasonNotice? = null,
    val showRestartScanHint: Boolean = false,
    val hasCachedScanResults: Boolean = false,
    val logs: List<LogEntry> = emptyList(),
)
