package com.example.usb

import android.hardware.usb.UsbConstants
import java.util.Locale

data class KnownWifiChipEntry(
    val vidPid: String,
    val chipName: String,
    val driverFamily: String,
    val requiredFirmware: String,
    val isSupportedByApp: Boolean,
    val note: String? = null,
)

data class OnlineUsbIdMatch(
    val vidPid: String,
    val vendorName: String?,
    val productName: String?,
    val fromCache: Boolean,
)

sealed interface OnlineLookupState {
    data object Loading : OnlineLookupState
    data class Found(val match: OnlineUsbIdMatch) : OnlineLookupState
    data class NotFoundOrOffline(val reason: String) : OnlineLookupState
}

object DongleChipCatalog {

    private val entriesList: List<KnownWifiChipEntry> = listOf(
        // MediaTek MT7601U (App-supported IDs: 148F:7601 & 148F:2878)
        KnownWifiChipEntry(
            vidPid = "148F:7601",
            chipName = "MediaTek MT7601U",
            driverFamily = "mt7601u",
            requiredFirmware = "mediatek/mt7601u.bin",
            isSupportedByApp = true,
            note = "Wi-Fi mode active (Ralink/MediaTek 802.11b/g/n)",
        ),
        KnownWifiChipEntry(
            vidPid = "148F:2878",
            chipName = "MediaTek MT7601U (Storage Mode)",
            driverFamily = "mt7601u",
            requiredFirmware = "mediatek/mt7601u.bin",
            isSupportedByApp = true,
            note = "ZeroCD storage mode — switches to 148F:7601",
        ),
        // Other MT7601U OEM IDs from Linux mt7601u/usb.c (not driven by this app's 148F-only pipeline)
        KnownWifiChipEntry("0B05:17D3", "MediaTek MT7601U (ASUS)", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("0E8D:760A", "MediaTek MT7601U", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("0E8D:760B", "MediaTek MT7601U", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("13D3:3431", "MediaTek MT7601U (AzureWave)", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("13D3:3434", "MediaTek MT7601U (AzureWave)", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("148F:760A", "MediaTek MT7601U", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("148F:760B", "MediaTek MT7601U", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("148F:760C", "MediaTek MT7601U", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("148F:760D", "MediaTek MT7601U", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("2001:3D04", "MediaTek MT7601U (D-Link)", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("2717:4106", "MediaTek MT7601U (Xiaomi)", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("2955:0001", "MediaTek MT7601U", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("2955:1001", "MediaTek MT7601U", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("2955:1003", "MediaTek MT7601U", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("2A5F:1000", "MediaTek MT7601U", "mt7601u", "mediatek/mt7601u.bin", false),
        KnownWifiChipEntry("7392:7710", "MediaTek MT7601U (Edimax)", "mt7601u", "mediatek/mt7601u.bin", false),

        // MediaTek MT7610U (802.11ac)
        KnownWifiChipEntry("0E8D:7610", "MediaTek MT7610U", "mt76x0u", "mediatek/mt7610u.bin", false),
        KnownWifiChipEntry("148F:7610", "MediaTek MT7610U", "mt76x0u", "mediatek/mt7610u.bin", false),
        KnownWifiChipEntry("2357:0105", "MediaTek MT7610U (TP-Link Archer T1U)", "mt76x0u", "mediatek/mt7610u.bin", false),
        KnownWifiChipEntry("2357:010B", "MediaTek MT7610U (TP-Link Archer T2U v1)", "mt76x0u", "mediatek/mt7610u.bin", false),
        KnownWifiChipEntry("2357:010D", "MediaTek MT7610U (TP-Link Archer T2UH)", "mt76x0u", "mediatek/mt7610u.bin", false),
        KnownWifiChipEntry("0B05:17DB", "MediaTek MT7610U (ASUS USB-AC50)", "mt76x0u", "mediatek/mt7610u.bin", false),
        KnownWifiChipEntry("2001:3D02", "MediaTek MT7610U (D-Link DWA-171)", "mt76x0u", "mediatek/mt7610u.bin", false),
        KnownWifiChipEntry("0E8D:7630", "MediaTek MT7630U / MT7610U", "mt76x0u", "mediatek/mt7610u.bin", false),
        KnownWifiChipEntry("0E8D:7650", "MediaTek MT7650U / MT7610U", "mt76x0u", "mediatek/mt7610u.bin", false),

        // MediaTek MT7612U (802.11ac 2x2)
        KnownWifiChipEntry("0E8D:7612", "MediaTek MT7612U", "mt76x2u", "mediatek/mt7662.bin + mediatek/mt7662_rom_patch.bin", false),
        KnownWifiChipEntry("0E8D:7662", "MediaTek MT7612U / MT7662U", "mt76x2u", "mediatek/mt7662.bin + mediatek/mt7662_rom_patch.bin", false),
        KnownWifiChipEntry("0B05:17EB", "MediaTek MT7612U (ASUS USB-AC55)", "mt76x2u", "mediatek/mt7662.bin + mediatek/mt7662_rom_patch.bin", false),
        KnownWifiChipEntry("0B05:17D2", "MediaTek MT7612U (ASUS USB-AC56)", "mt76x2u", "mediatek/mt7662.bin + mediatek/mt7662_rom_patch.bin", false),
        KnownWifiChipEntry("045E:02E6", "MediaTek MT7612U (Xbox Wireless Adapter)", "mt76x2u", "mediatek/mt7662.bin + mediatek/mt7662_rom_patch.bin", false),
        KnownWifiChipEntry("0846:9053", "MediaTek MT7612U (Netgear A6210)", "mt76x2u", "mediatek/mt7662.bin + mediatek/mt7662_rom_patch.bin", false),

        // Realtek RTL8188FTV / RTL8188FU
        KnownWifiChipEntry(
            vidPid = "0BDA:F179",
            chipName = "Realtek RTL8188FTV / RTL8188FU",
            driverFamily = "rtl8xxxu / rtl8188fu",
            requiredFirmware = "rtl8188fufw.bin",
            isSupportedByApp = false,
            note = "Not yet supported (linux-firmware: rtlwifi/rtl8188fufw.bin)",
        ),

        // Realtek RTL8188EU
        KnownWifiChipEntry("0BDA:8179", "Realtek RTL8188EU", "r8188eu / rtl8xxxu", "rtlwifi/rtl8188eufw.bin", false),
        KnownWifiChipEntry("0BDA:0179", "Realtek RTL8188EU (RTL8188ETV)", "r8188eu / rtl8xxxu", "rtlwifi/rtl8188eufw.bin", false),
        KnownWifiChipEntry("2357:010C", "Realtek RTL8188EU (TP-Link TL-WN725N v2/v3)", "r8188eu / rtl8xxxu", "rtlwifi/rtl8188eufw.bin", false),
        KnownWifiChipEntry("2357:0109", "Realtek RTL8188EU (TP-Link TL-WN823N v2)", "r8188eu / rtl8xxxu", "rtlwifi/rtl8188eufw.bin", false),
        KnownWifiChipEntry("2001:330F", "Realtek RTL8188EU (D-Link DWA-125 D1)", "r8188eu / rtl8xxxu", "rtlwifi/rtl8188eufw.bin", false),
        KnownWifiChipEntry("2001:3310", "Realtek RTL8188EU (D-Link DWA-123 D1)", "r8188eu / rtl8xxxu", "rtlwifi/rtl8188eufw.bin", false),
        KnownWifiChipEntry("2001:3311", "Realtek RTL8188EU (D-Link GO-USB-N150)", "r8188eu / rtl8xxxu", "rtlwifi/rtl8188eufw.bin", false),
        KnownWifiChipEntry("0DF6:0076", "Realtek RTL8188EU (Sitecom)", "r8188eu / rtl8xxxu", "rtlwifi/rtl8188eufw.bin", false),
        KnownWifiChipEntry("07B8:8179", "Realtek RTL8188EU (AboCom)", "r8188eu / rtl8xxxu", "rtlwifi/rtl8188eufw.bin", false),

        // Realtek RTL8188CUS
        KnownWifiChipEntry("0BDA:8176", "Realtek RTL8188CUS", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("7392:7811", "Realtek RTL8188CUS (Edimax EW-7811Un)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("2001:3308", "Realtek RTL8188CUS (D-Link DWA-121)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("050D:1102", "Realtek RTL8188CUS (Belkin N150)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("06F8:E033", "Realtek RTL8188CUS (Hercules)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("0DF6:0052", "Realtek RTL8188CUS (Sitecom WLA-1100)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("2019:AB2A", "Realtek RTL8188CUS (Planex)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("2019:ED17", "Realtek RTL8188CUS (Planex GW-USNano2)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),

        // Realtek RTL8192CU
        KnownWifiChipEntry("0BDA:8178", "Realtek RTL8192CU", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("0BDA:8177", "Realtek RTL8192CU (RTL8188RU)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("0BDA:817A", "Realtek RTL8192CU (RTL8188CE-VAU)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("0BDA:817B", "Realtek RTL8192CU (RTL8188CUS Slim)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("0BDA:817C", "Realtek RTL8192CU (RTL8192CE-VAU)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("0BDA:817D", "Realtek RTL8192CU (RTL8723AU)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("0BDA:817E", "Realtek RTL8192CU (RTL8188CE)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("0BDA:817F", "Realtek RTL8192CU (RTL8192CE)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("050D:2102", "Realtek RTL8192CU (Belkin N300)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("050D:2103", "Realtek RTL8192CU (Belkin Surf)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("2001:3307", "Realtek RTL8192CU (D-Link DWA-131 B1)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("2001:3309", "Realtek RTL8192CU (D-Link DWA-133)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("7392:7822", "Realtek RTL8192CU (Edimax EW-7822UAC/Un)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("0846:9041", "Realtek RTL8192CU (Netgear WNA1000M)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),
        KnownWifiChipEntry("0B05:17AB", "Realtek RTL8192CU (ASUS USB-N13 B1)", "rtl8192cu / rtl8xxxu", "rtlwifi/rtl8192cufw.bin", false),

        // Ralink RT5370
        KnownWifiChipEntry("148F:5370", "Ralink RT5370", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("148F:5372", "Ralink RT5372 / RT5370", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("0411:01A2", "Ralink RT5370 (Buffalo)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("07D1:3C1A", "Ralink RT5370 (D-Link)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("13D3:3365", "Ralink RT5370 (AzureWave)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("2001:3C19", "Ralink RT5370 (D-Link DWA-125 B1)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("2001:3C1A", "Ralink RT5370 (D-Link DWA-123)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("2019:ED19", "Ralink RT5370 (Planex)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("7392:7718", "Ralink RT5370 (Edimax)", "rt2800usb", "rt2870.bin", false),

        // Ralink RT3070
        KnownWifiChipEntry("148F:3070", "Ralink RT3070", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("148F:3071", "Ralink RT3071 / RT3070", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("148F:3072", "Ralink RT3072 / RT3070", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("148F:2070", "Ralink RT2070 / RT3070", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("0411:015D", "Ralink RT3070 (Buffalo WLI-UC-GN)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("07D1:3C0F", "Ralink RT3070 (D-Link DWA-125 A1)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("0B05:1784", "Ralink RT3070 (ASUS USB-N13)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("13D3:3273", "Ralink RT3070 (AzureWave)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("1737:0077", "Ralink RT3070 (Linksys WUSB54GC v3)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("2001:3C09", "Ralink RT3070 (D-Link DWA-140 B2)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("2019:AB25", "Ralink RT3070 (Planex GW-USMicroN)", "rt2800usb", "rt2870.bin", false),
        KnownWifiChipEntry("7392:7711", "Ralink RT3070 (Edimax EW-7711UTn)", "rt2800usb", "rt2870.bin", false),
    )

    private val byVidPid: Map<String, KnownWifiChipEntry> =
        entriesList.associateBy { it.vidPid.uppercase(Locale.US) }

    val totalChipEntriesCount: Int
        get() = entriesList.size

    val chipFamilySummaries: List<KnownWifiChipEntry> = listOf(
        byVidPid.getValue("148F:7601"),
        byVidPid.getValue("148F:2878"),
        byVidPid.getValue("0E8D:7610"),
        byVidPid.getValue("0E8D:7612"),
        byVidPid.getValue("0BDA:F179"),
        byVidPid.getValue("0BDA:8179"),
        byVidPid.getValue("0BDA:8176"),
        byVidPid.getValue("0BDA:8178"),
        byVidPid.getValue("148F:5370"),
        byVidPid.getValue("148F:3070"),
    )

    fun formatVidPid(vendorId: Int, productId: Int): String =
        "%04X:%04X".format(Locale.US, vendorId and 0xFFFF, productId and 0xFFFF)

    fun lookupBuiltInChip(vendorId: Int, productId: Int): KnownWifiChipEntry? =
        byVidPid[formatVidPid(vendorId, productId)]

    fun lookupBuiltInChip(vidPid: String): KnownWifiChipEntry? =
        byVidPid[vidPid.trim().uppercase(Locale.US)]

    fun usbClassName(usbClass: Int): String = when (usbClass and 0xFF) {
        UsbConstants.USB_CLASS_PER_INTERFACE -> "Per-Interface"
        UsbConstants.USB_CLASS_AUDIO -> "Audio"
        UsbConstants.USB_CLASS_COMM -> "CDC Communications"
        UsbConstants.USB_CLASS_HID -> "HID"
        UsbConstants.USB_CLASS_PHYSICA -> "Physical"
        UsbConstants.USB_CLASS_STILL_IMAGE -> "Still Image"
        UsbConstants.USB_CLASS_PRINTER -> "Printer"
        UsbConstants.USB_CLASS_MASS_STORAGE -> "Mass Storage"
        UsbConstants.USB_CLASS_HUB -> "USB Hub"
        UsbConstants.USB_CLASS_CDC_DATA -> "CDC Data"
        UsbConstants.USB_CLASS_CSCID -> "Smart Card"
        UsbConstants.USB_CLASS_CONTENT_SEC -> "Content Security"
        UsbConstants.USB_CLASS_VIDEO -> "Video"
        UsbConstants.USB_CLASS_WIRELESS_CONTROLLER -> "Wireless Controller"
        UsbConstants.USB_CLASS_MISC -> "Miscellaneous"
        UsbConstants.USB_CLASS_APP_SPEC -> "Application Specific"
        UsbConstants.USB_CLASS_VENDOR_SPEC -> "Vendor Specific"
        else -> "Class 0x%02X".format(Locale.US, usbClass and 0xFF)
    }

    fun formatDeviceClass(
        deviceClass: Int,
        deviceSubclass: Int,
        deviceProtocol: Int,
        interfaces: List<UsbInterfaceSummary>,
    ): String {
        val hex = "0x%02X".format(Locale.US, deviceClass and 0xFF)
        val base = "$hex (${usbClassName(deviceClass)})"
        val ifaceClasses = interfaces
            .map { it.interfaceClass }
            .distinct()
            .filter { it != UsbConstants.USB_CLASS_PER_INTERFACE }
        return if ((deviceClass and 0xFF) == UsbConstants.USB_CLASS_PER_INTERFACE && ifaceClasses.isNotEmpty()) {
            val ifDesc = ifaceClasses.joinToString(", ") { cls ->
                "0x%02X %s".format(Locale.US, cls and 0xFF, usbClassName(cls))
            }
            "$base · Interface: $ifDesc"
        } else if (deviceSubclass != 0 || deviceProtocol != 0) {
            "$base · %02X/%02X".format(Locale.US, deviceSubclass and 0xFF, deviceProtocol and 0xFF)
        } else {
            base
        }
    }

    fun inferUsbSpeed(
        usbVersion: String?,
        interfaces: List<UsbInterfaceSummary>,
    ): String {
        val cleanVer = usbVersion?.trim()?.takeIf { it.isNotEmpty() }
        val maxBulkPacket = interfaces
            .flatMap { it.endpoints }
            .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            .maxOfOrNull { it.maxPacketSize } ?: 0
        val maxAnyPacket = interfaces
            .flatMap { it.endpoints }
            .maxOfOrNull { it.maxPacketSize } ?: 0

        val isUsb3Ver = cleanVer?.startsWith("3.") == true
        val isUsb2OrHigherVer = cleanVer != null && (cleanVer.startsWith("2.") || isUsb3Ver)

        val speedTier = when {
            isUsb3Ver || maxBulkPacket >= 1024 -> "SuperSpeed (5+ Gbps)"
            maxBulkPacket >= 512 || (maxAnyPacket >= 512 && isUsb2OrHigherVer) -> "High-Speed (480 Mbps)"
            maxAnyPacket in 16..64 || cleanVer?.startsWith("1.1") == true -> "Full-Speed (12 Mbps)"
            maxAnyPacket in 1..8 -> "Low-Speed (1.5 Mbps)"
            isUsb2OrHigherVer -> "USB 2.0 (speed inferred 480/12 Mbps)"
            cleanVer != null -> "USB $cleanVer"
            else -> "Unknown USB speed"
        }
        return if (cleanVer != null && !speedTier.contains(cleanVer)) {
            "$speedTier · USB $cleanVer"
        } else {
            speedTier
        }
    }

    data class UnsupportedChipGuidance(
        val chipAndDriverFamily: String,
        val firmwareFileAndSource: String,
        val referenceLinuxDriver: String,
        val missingInThisApp: String,
    )

    fun buildUnsupportedGuidance(
        vidPid: String,
        builtInChip: KnownWifiChipEntry?,
        onlineState: OnlineLookupState?,
        productName: String?,
        manufacturerName: String?,
    ): UnsupportedChipGuidance {
        val normVidPid = vidPid.trim().uppercase(Locale.US)
        val vidHex = normVidPid.substringBefore(':').uppercase(Locale.US)
        val onlineMatch = (onlineState as? OnlineLookupState.Found)?.match

        if (builtInChip != null) {
            val driverPort = when {
                builtInChip.driverFamily.contains("rtl8188fu") ->
                    "rtl8xxxu (Linux mainline drivers/net/wireless/realtek/rtl8xxxu) or rtl8188fu out-of-tree driver"
                builtInChip.driverFamily.contains("rtl8xxxu") || builtInChip.driverFamily.contains("r8188eu") || builtInChip.driverFamily.contains("rtl8192cu") ->
                    "rtl8xxxu (Linux mainline drivers/net/wireless/realtek/rtl8xxxu)"
                builtInChip.driverFamily == "mt7601u" ->
                    "mt76 / mt7601u (Linux drivers/net/wireless/mediatek/mt7601u)"
                builtInChip.driverFamily.startsWith("mt76") ->
                    "mt76 (${builtInChip.driverFamily}, Linux drivers/net/wireless/mediatek/mt76)"
                builtInChip.driverFamily.contains("rt2800usb") ->
                    "rt2800usb (Linux drivers/net/wireless/ralink/rt2x00/rt2800usb.c)"
                else -> "Linux wireless USB driver (${builtInChip.driverFamily})"
            }
            val fwRepoNote = if (builtInChip.vidPid == "0BDA:F179") {
                "${builtInChip.requiredFirmware} — Download from the linux-firmware repository (rtlwifi/rtl8188fufw.bin at git.kernel.org/pub/scm/linux/kernel/git/firmware/linux-firmware.git)"
            } else {
                "${builtInChip.requiredFirmware} — Download from the linux-firmware repository (git.kernel.org/pub/scm/linux/kernel/git/firmware/linux-firmware.git)"
            }
            val missing = if (builtInChip.driverFamily == "mt7601u") {
                "VID:PID $normVidPid is not allowlisted in this app's 148F:7601 / 148F:2878 pipeline, and any OEM ZeroCD/EEPROM/RF quirks must be verified."
            } else {
                "Chip-specific firmware uploader for ${builtInChip.requiredFirmware}, USB control/bulk register & RF/BBP init, TX/RX descriptor framing, and key-table engine (currently only MediaTek MT7601U 148F:7601 is implemented)."
            }
            return UnsupportedChipGuidance(
                chipAndDriverFamily = "${builtInChip.chipName} · Driver family: ${builtInChip.driverFamily} (Not yet supported)",
                firmwareFileAndSource = fwRepoNote,
                referenceLinuxDriver = driverPort,
                missingInThisApp = missing,
            )
        }

        val vendorHint = onlineMatch?.vendorName
            ?: manufacturerName?.takeIf { it.isNotBlank() }
            ?: "Unknown vendor ($vidHex)"
        val productHint = onlineMatch?.productName
            ?: productName?.takeIf { it.isNotBlank() }
            ?: "Unknown USB device ($normVidPid)"
        val guessedFamily = when (vidHex) {
            "0BDA" -> Pair("Realtek USB Wi-Fi (family inferred from VID 0BDA)", "rtl8xxxu (drivers/net/wireless/realtek/rtl8xxxu)")
            "0E8D", "148F" -> Pair("MediaTek / Ralink USB Wi-Fi (family inferred from VID $vidHex)", "mt76 or rt2800usb (drivers/net/wireless/mediatek/mt76)")
            "0CF3" -> Pair("Qualcomm Atheros USB Wi-Fi (family inferred from VID 0CF3)", "ath9k_htc / ath10k (drivers/net/wireless/ath/)")
            "0A5C" -> Pair("Broadcom USB Wi-Fi (family inferred from VID 0A5C)", "brcmfmac (drivers/net/wireless/broadcom/brcm80211/brcmfmac)")
            else -> Pair("Unidentified chip / driver family for $normVidPid", "Identify chipset from usb.ids / lsusb, then port matching Linux driver (e.g. rtl8xxxu for Realtek, mt76 for MediaTek, rt2800usb for Ralink)")
        }

        return UnsupportedChipGuidance(
            chipAndDriverFamily = "$vendorHint — $productHint · ${guessedFamily.first}",
            firmwareFileAndSource = "Chip-specific firmware .bin required after chipset identification — fetch from the linux-firmware repository (git.kernel.org/pub/scm/linux/kernel/git/firmware/linux-firmware.git)",
            referenceLinuxDriver = guessedFamily.second,
            missingInThisApp = "Catalog entry for $normVidPid, chip firmware downloader/loader, register/EEPROM/PHY initialization, and userspace TX/RX USB protocol (only MediaTek MT7601U 148F:7601 is implemented).",
        )
    }

    fun formatGuidanceCopyReport(
        vidPid: String,
        manufacturerName: String?,
        productName: String?,
        deviceClass: String,
        endpointsSummary: String,
        usbSpeed: String,
        builtInChip: KnownWifiChipEntry?,
        onlineState: OnlineLookupState?,
        firstSeenText: String? = null,
        lastSeenText: String? = null,
    ): String {
        val guidance = buildUnsupportedGuidance(
            vidPid = vidPid,
            builtInChip = builtInChip,
            onlineState = onlineState,
            productName = productName,
            manufacturerName = manufacturerName,
        )
        return buildString {
            appendLine("=== USB Dongle Report: $vidPid ===")
            appendLine("Status: ${if (builtInChip?.isSupportedByApp == true) "Supported" else "Not yet supported"}")
            appendLine("Manufacturer: ${manufacturerName?.takeIf { it.isNotBlank() } ?: "Not reported"}")
            appendLine("Product: ${productName?.takeIf { it.isNotBlank() } ?: "Not reported"}")
            appendLine("Device class: $deviceClass")
            appendLine("Endpoints: $endpointsSummary")
            appendLine("USB speed: $usbSpeed")
            if (!firstSeenText.isNullOrBlank()) appendLine("First seen: $firstSeenText")
            if (!lastSeenText.isNullOrBlank()) appendLine("Last seen: $lastSeenText")
            appendLine()
            appendLine("What you need:")
            appendLine("1. Chip & driver family: ${guidance.chipAndDriverFamily}")
            appendLine("2. Firmware file & source: ${guidance.firmwareFileAndSource}")
            appendLine("3. Reference Linux driver to port: ${guidance.referenceLinuxDriver}")
            appendLine("4. Missing in this app: ${guidance.missingInThisApp}")
        }.trimEnd()
    }
}
