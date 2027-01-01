package com.example.usb

import java.util.Locale

enum class CauseLikelihood(val rankWeight: Int, val label: String) {
    HIGH(3, "HIGH"),
    MEDIUM(2, "MEDIUM"),
    LOW(1, "LOW"),
}

enum class DiagnosticDomain {
    AUTO,
    UPDATE_CHECK,
    APK_INSTALL,
    USB_STAGE1,
    WIFI_STEP_OR_LINK,
}

data class DiagnosedCause(
    val id: String,
    val title: String,
    val likelihood: CauseLikelihood,
    val likelihoodScore: Int,
    val suggestedFix: String,
    val evidence: List<String>,
)

data class FailureDiagnosticInput(
    val failingItem: String,
    val errorText: String,
    val domain: DiagnosticDomain = DiagnosticDomain.AUTO,
    val comReg0Hex: String? = null,
    val macSysCtrlHex: String? = null,
    val bbpR0Hex: String? = null,
    val rateCtlHex: String? = null,
    val rssiDbm: Int? = null,
    val channel: Int? = null,
    val txRetries: Long = 0L,
    val rxErrors: Long = 0L,
    val txQueueDrops: Long = 0L,
    val usbTxFailures: Long = 0L,
    val usbRxFailures: Long = 0L,
    val httpStatusCode: Int? = null,
    val rateLimitRemaining: Int? = null,
    val canRequestPackageInstalls: Boolean? = null,
    val recentLogs: List<LogEntry> = emptyList(),
)

data class FailureDiagnosticsReport(
    val failingItem: String,
    val errorText: String,
    val registerCounterSummary: String,
    val rankedCauses: List<DiagnosedCause>,
    val timestampMs: Long = System.currentTimeMillis(),
) {
    fun formatForCopyReport(): String = buildString {
        appendLine("=== FAILURE DIAGNOSTICS REPORT ===")
        appendLine("Failing item: $failingItem")
        appendLine("Error: $errorText")
        if (registerCounterSummary.isNotBlank()) {
            appendLine("Registers & counters: $registerCounterSummary")
        }
        appendLine("Ranked possible causes (${rankedCauses.size}):")
        rankedCauses.forEachIndexed { index, cause ->
            appendLine("${index + 1}. [${cause.likelihood.label}] ${cause.title}")
            appendLine("   Fix: ${cause.suggestedFix}")
            if (cause.evidence.isNotEmpty()) {
                appendLine("   Evidence: ${cause.evidence.joinToString(" | ")}")
            }
        }
    }.trimEnd()
}

object FailureDiagnosticsEngine {

    fun resolveDomain(input: FailureDiagnosticInput): DiagnosticDomain {
        if (input.domain != DiagnosticDomain.AUTO) return input.domain
        val itemLower = input.failingItem.lowercase(Locale.US)
        val combinedLower = "$itemLower\n${input.errorText.lowercase(Locale.US)}"
        return when {
            itemLower.contains("apk") ||
                combinedLower.contains("unknown app") ||
                combinedLower.contains("install_packages") ||
                combinedLower.contains("fileprovider") ||
                (itemLower.contains("update") && combinedLower.contains("install")) -> DiagnosticDomain.APK_INSTALL
            itemLower.contains("update") || itemLower.contains("github") -> DiagnosticDomain.UPDATE_CHECK
            itemLower.contains("stage-1") || combinedLower.contains("0bda:f179") -> DiagnosticDomain.USB_STAGE1
            else -> DiagnosticDomain.WIFI_STEP_OR_LINK
        }
    }

    fun analyze(input: FailureDiagnosticInput): FailureDiagnosticsReport {
        val domain = resolveDomain(input)
        val isWifiDomain = domain == DiagnosticDomain.WIFI_STEP_OR_LINK
        val isUpdateDomain = domain == DiagnosticDomain.UPDATE_CHECK
        val isApkDomain = domain == DiagnosticDomain.APK_INSTALL
        val isStage1Domain = domain == DiagnosticDomain.USB_STAGE1

        val errorLower = input.errorText.lowercase(Locale.US)
        val itemLower = input.failingItem.lowercase(Locale.US)
        val combinedText = "$itemLower\n$errorLower"

        // Never let historical Wi-Fi/RF logs pollute Update, APK Install, or Stage-1 diagnostics
        val relevantLogs = when (domain) {
            DiagnosticDomain.UPDATE_CHECK,
            DiagnosticDomain.APK_INSTALL,
            -> emptyList()
            DiagnosticDomain.USB_STAGE1 -> input.recentLogs.takeLast(20).filter { entry ->
                val t = "${entry.title} ${entry.detail.orEmpty()}".lowercase(Locale.US)
                t.contains("stage-1") || t.contains("usb") || t.contains("0bda") || t.contains("permission") || t.contains("endpoint")
            }
            else -> input.recentLogs.takeLast(60)
        }

        val logStrings = relevantLogs.map { entry ->
            val detailPart = entry.detail?.replace('\n', ' ')?.take(140)
            if (detailPart.isNullOrBlank()) {
                "[${entry.level.name}] ${entry.title}"
            } else {
                "[${entry.level.name}] ${entry.title} ($detailPart)"
            }
        }
        val logTextLower = logStrings.joinToString("\n").lowercase(Locale.US)
        val allTextLower = "$combinedText\n$logTextLower"
        val hasUsbDetachEvidence = allTextLower.contains("usb detached") ||
            allTextLower.contains("device detached") ||
            allTextLower.contains("enodev") ||
            allTextLower.contains("unplugged") ||
            (
                (allTextLower.contains("detached") || allTextLower.contains("replug") || allTextLower.contains("removed")) &&
                    (allTextLower.contains("controltransfer") || allTextLower.contains("ret=-1") || allTextLower.contains("returned -1"))
                )

        val registerCounterParts = buildList {
            if (isWifiDomain) {
                input.comReg0Hex?.let { add("COM_REG0=$it") }
                input.macSysCtrlHex?.let { add("MAC_SYS_CTRL=$it") }
                input.bbpR0Hex?.let { add("BBP_R0=$it") }
                input.rateCtlHex?.let { add("rate_ctl=$it") }
                input.rssiDbm?.let { add("RSSI=${it}dBm") }
                input.channel?.let { add("ch=$it") }
                if (input.txRetries > 0L) add("txRetries=${input.txRetries}")
                if (input.rxErrors > 0L) add("rxErrors=${input.rxErrors}")
                if (input.txQueueDrops > 0L) add("txQueueDrops=${input.txQueueDrops}")
            }
            if (isWifiDomain || isStage1Domain) {
                if (input.usbTxFailures > 0L) add("usbTxFail=${input.usbTxFailures}")
                if (input.usbRxFailures > 0L) add("usbRxFail=${input.usbRxFailures}")
            }
            if (isUpdateDomain || isApkDomain) {
                input.httpStatusCode?.let { add("HTTP=$it") }
                input.rateLimitRemaining?.let { add("RateLimitRemaining=$it") }
            }
        }
        val registerCounterSummary = if (registerCounterParts.isEmpty()) {
            when (domain) {
                DiagnosticDomain.UPDATE_CHECK -> "GitHub Releases API check"
                DiagnosticDomain.APK_INSTALL -> "Android APK installer check"
                DiagnosticDomain.USB_STAGE1 -> "Stage-1 USB probe"
                else -> "No live registers or error counters captured"
            }
        } else {
            registerCounterParts.joinToString(", ")
        }

        val candidates = mutableListOf<DiagnosedCause>()

        // 1. Wrong WPA2 Password / MIC mismatch (Wi-Fi domain only)
        if (isWifiDomain) {
            var score = 0
            val evidence = mutableListOf<String>()
            if (allTextLower.contains("mic fail") || allTextLower.contains("m3 mic") || allTextLower.contains("mic error")) {
                score += 60
                evidence += findMatchingLogLines(logStrings, "mic", input.errorText)
            }
            if (allTextLower.contains("wrong password") || allTextLower.contains("passphrase") || allTextLower.contains("psk")) {
                score += 55
                evidence += input.errorText
            }
            if (allTextLower.contains("m1") && (allTextLower.contains("m3 timeout") || allTextLower.contains("m2"))) {
                score += 35
                evidence += findMatchingLogLines(logStrings, "eapol", "m3")
            }
            if (itemLower.contains("wpa2") || itemLower.contains("handshake") || itemLower.contains("connect")) {
                if (allTextLower.contains("deauth") || allTextLower.contains("timeout")) {
                    score += 20
                }
            }
            if (score >= 30) {
                candidates += DiagnosedCause(
                    id = "wrong_password",
                    title = "Wrong Wi-Fi password or WPA2 PSK mismatch",
                    likelihood = scoreToLikelihood(score),
                    likelihoodScore = score,
                    suggestedFix = "Verify the Wi-Fi passphrase (8–63 characters, case-sensitive), re-enter it in the expanded network row, and tap Connect.",
                    evidence = cleanEvidence(evidence, listOf("Item=${input.failingItem}", input.errorText)),
                )
            }
        }

        // 2. GitHub Rate Limit / HTTP 403 / 429 (Update check domain only)
        if (isUpdateDomain) {
            var score = 0
            val evidence = mutableListOf<String>()
            if (input.httpStatusCode == 403 || input.httpStatusCode == 429 || input.rateLimitRemaining == 0) {
                score += 85
                evidence += "HTTP=${input.httpStatusCode ?: "N/A"}, rateLimitRemaining=${input.rateLimitRemaining ?: "N/A"}"
            }
            if (combinedText.contains("rate limit") || combinedText.contains("429") || combinedText.contains("403")) {
                score += 60
                evidence += input.errorText
            }
            if (score >= 35) {
                candidates += DiagnosedCause(
                    id = "github_rate_limit",
                    title = "GitHub API rate limit reached",
                    likelihood = scoreToLikelihood(score),
                    likelihoodScore = score,
                    suggestedFix = "Wait for the GitHub unauthenticated API quota reset window (usually up to 60 minutes) and retry checking for updates later.",
                    evidence = cleanEvidence(evidence, listOf(input.errorText)),
                )
            }
        }

        // 3. No Internet / DNS / Offline (Update check, Wi-Fi domain, or APK download network errors)
        if (isUpdateDomain || isWifiDomain || isApkDomain) {
            var score = 0
            val evidence = mutableListOf<String>()
            if (allTextLower.contains("no internet") ||
                allTextLower.contains("offline") ||
                allTextLower.contains("unknownhost") ||
                allTextLower.contains("network is unreachable") ||
                allTextLower.contains("connectexception") ||
                allTextLower.contains("failed to connect") ||
                allTextLower.contains("dns lookup fail")
            ) {
                score += 75
                evidence += findMatchingLogLines(logStrings, "unknownhost", "unreachable", "offline", "dns", input.errorText)
            } else if ((isUpdateDomain || isApkDomain) && allTextLower.contains("timeout")) {
                score += 55
                evidence += input.errorText
            }
            if (score >= 35) {
                candidates += DiagnosedCause(
                    id = "no_internet",
                    title = "No internet connectivity or DNS unreachable",
                    likelihood = scoreToLikelihood(score),
                    likelihoodScore = score,
                    suggestedFix = if (isUpdateDomain || isApkDomain) {
                        "Connect the phone to working Wi-Fi or cellular data before checking or downloading app updates."
                    } else {
                        "Verify router upstream WAN access, test DNS resolution in Diagnostics, and check that another VPN is not blocking traffic."
                    },
                    evidence = cleanEvidence(evidence, listOf(input.errorText)),
                )
            }
        }

        // 4. Firmware not loaded / COM_REG0 != 1 / 0x8000 boundary (Wi-Fi domain only)
        if (isWifiDomain) {
            var score = 0
            val evidence = mutableListOf<String>()
            val reg0Zero = input.comReg0Hex?.let {
                it.equals("0x00000000", ignoreCase = true) || it.equals("0xFFFFFFFF", ignoreCase = true) || it == "0"
            } == true
            if (reg0Zero) {
                score += 55
                evidence += "COM_REG0=${input.comReg0Hex} (expected non-zero / 0x00000001)"
            }
            if (allTextLower.contains("firmware not running") ||
                allTextLower.contains("firmware not cached") ||
                allTextLower.contains("0x8000") ||
                allTextLower.contains("com_reg0") ||
                allTextLower.contains("ilm") ||
                allTextLower.contains("dlm")
            ) {
                score += 50
                evidence += findMatchingLogLines(logStrings, "firmware", "com_reg0", "0x8000", input.errorText)
            }
            if (score >= 30) {
                candidates += DiagnosedCause(
                    id = "firmware_not_loaded",
                    title = "MT7601U firmware not loaded or MCU did not boot",
                    likelihood = scoreToLikelihood(score),
                    likelihoodScore = score,
                    suggestedFix = "Run Step 3 Firmware Upload (uses bundled mt7601u.bin with skip_vendor_reset=ON and 4096 B chunks). If COM_REG0 stays 0x00000000, replug the dongle so its RAM resets.",
                    evidence = cleanEvidence(evidence, listOf(registerCounterSummary)),
                )
            }
        }

        // 5. MCU command timeout / EP0 controlTransfer stall (Wi-Fi or Stage-1 USB domain)
        if ((isWifiDomain || isStage1Domain) && !hasUsbDetachEvidence) {
            var score = 0
            val evidence = mutableListOf<String>()
            if (allTextLower.contains("mcu") && (allTextLower.contains("timeout") || allTextLower.contains("no response") || allTextLower.contains("fail"))) {
                score += 65
                evidence += findMatchingLogLines(logStrings, "mcu", "timeout", "ep 0x85", input.errorText)
            }
            if (allTextLower.contains("controltransfer") || allTextLower.contains("returned -1") || allTextLower.contains("ep0") || allTextLower.contains("vendor")) {
                score += 45
                evidence += findMatchingLogLines(logStrings, "controltransfer", "returned -1", "attempt", input.errorText)
            }
            if (score >= 30) {
                candidates += DiagnosedCause(
                    id = "mcu_timeout",
                    title = if (isStage1Domain) {
                        "USB EP0 vendor control read timed out or stalled"
                    } else {
                        "MCU command timeout or USB EP0 control stall"
                    },
                    likelihood = scoreToLikelihood(score),
                    likelihoodScore = score,
                    suggestedFix = "Check USB OTG power & cable contact, unplug the dongle for 3 seconds, replug it, and retry.",
                    evidence = cleanEvidence(evidence, listOf(input.errorText, registerCounterSummary)),
                )
            }
        }

        // 6. USB / OTG Power Brownout or Loose Cable (Wi-Fi or Stage-1 USB domain)
        if (isWifiDomain || isStage1Domain) {
            var score = 0
            val evidence = mutableListOf<String>()
            if (hasUsbDetachEvidence) {
                score = 120
                evidence += findMatchingLogLines(logStrings, "usb detached", "detached", "enodev", "controltransfer", "ret=-1", input.errorText)
                if (evidence.isEmpty()) {
                    evidence += "USB detached or detach-linked controlTransfer ret=-1 detected"
                }
            }
            if (input.usbTxFailures > 0L || input.usbRxFailures > 0L) {
                score += 55
                evidence += "usbTxFailures=${input.usbTxFailures}, usbRxFailures=${input.usbRxFailures}"
            }
            if (allTextLower.contains("usb detached") ||
                allTextLower.contains("device detached") ||
                allTextLower.contains("bulktransfer") ||
                allTextLower.contains("claiminterface") ||
                allTextLower.contains("claim interface") ||
                allTextLower.contains("opendevice") ||
                allTextLower.contains("usbdeviceconnection") ||
                allTextLower.contains("power") ||
                allTextLower.contains("otg") ||
                allTextLower.contains("enodev") ||
                allTextLower.contains("urb") ||
                allTextLower.contains("detached")
            ) {
                score += 45
                evidence += findMatchingLogLines(logStrings, "detached", "bulk", "claim", "opendevice", "connection", "urb", input.errorText)
            }
            if (hasUsbDetachEvidence) {
                score = maxOf(score, 120)
            }
            if (score >= 25) {
                candidates += DiagnosedCause(
                    id = "usb_otg_power_cable",
                    title = "Insufficient USB OTG power, loose connector, or faulty OTG cable",
                    likelihood = scoreToLikelihood(score),
                    likelihoodScore = score,
                    suggestedFix = "Use a sturdy direct USB-C/Micro-USB OTG adapter or powered Y-cable, reseat the dongle firmly, and avoid low-power passive hubs.",
                    evidence = cleanEvidence(evidence, listOf(input.errorText)),
                )
            }
        }

        // 7. Dongle stuck / needs replug / Mass Storage mode / MAC_SYS_CTRL not 0 (Wi-Fi domain only)
        if (isWifiDomain && !hasUsbDetachEvidence) {
            var score = 0
            val evidence = mutableListOf<String>()
            if (allTextLower.contains("148f:2878") ||
                allTextLower.contains("not found") ||
                allTextLower.contains("mac_sys_ctrl != 0") ||
                allTextLower.contains("restorefailed") ||
                allTextLower.contains("replug") ||
                allTextLower.contains("re-enum")
            ) {
                score += 55
                evidence += findMatchingLogLines(logStrings, "148f:2878", "mac_sys_ctrl", "not found", "re-enum", input.errorText)
            }
            if (input.macSysCtrlHex != null && !input.macSysCtrlHex.equals("0x00000000", ignoreCase = true) &&
                (allTextLower.contains("restore") || allTextLower.contains("halt"))
            ) {
                score += 35
                evidence += "MAC_SYS_CTRL=${input.macSysCtrlHex}"
            }
            if (score >= 30) {
                candidates += DiagnosedCause(
                    id = "dongle_needs_replug",
                    title = "USB dongle is stuck or still in 148F:2878 storage mode and needs replug",
                    likelihood = scoreToLikelihood(score),
                    likelihoodScore = score,
                    suggestedFix = "Unplug the USB Wi-Fi dongle completely for 3–5 seconds, plug it back in, tap Refresh USB devices, and approve the permission prompt.",
                    evidence = cleanEvidence(evidence, listOf(input.errorText, registerCounterSummary)),
                )
            }
        }

        // 8. Weak Signal (Wi-Fi domain only)
        if (isWifiDomain) {
            var score = 0
            val evidence = mutableListOf<String>()
            val rssi = input.rssiDbm
            if (rssi != null && rssi <= -78) {
                score += if (rssi <= -84) 70 else 50
                evidence += "RSSI=$rssi dBm"
            }
            if (input.txRetries >= 40L) {
                score += 35
                evidence += "txRetries=${input.txRetries}"
            }
            if (allTextLower.contains("ap not found") ||
                (allTextLower.contains("not found") && itemLower.contains("auth")) ||
                allTextLower.contains("no beacon") ||
                allTextLower.contains("weak signal")
            ) {
                score += 35
                evidence += findMatchingLogLines(logStrings, "rssi", "beacon", "not found", input.errorText)
            }
            if (score >= 30) {
                candidates += DiagnosedCause(
                    id = "weak_signal",
                    title = "Weak Wi-Fi signal or RF interference",
                    likelihood = scoreToLikelihood(score),
                    likelihoodScore = score,
                    suggestedFix = "Move closer to the router (target RSSI >= -70 dBm), reduce obstacles, and re-scan all channels 1–13.",
                    evidence = cleanEvidence(evidence, listOf("RSSI=${input.rssiDbm ?: "N/A"} dBm", input.errorText)),
                )
            }
        }

        // 9. Router Security / Channel / Band issue (Wi-Fi domain only)
        if (isWifiDomain) {
            var score = 0
            val evidence = mutableListOf<String>()
            if (allTextLower.contains("rsn") ||
                allTextLower.contains("wpa3") ||
                allTextLower.contains("tkip") ||
                allTextLower.contains("pmf") ||
                allTextLower.contains("assoc status") ||
                allTextLower.contains("auth status") ||
                allTextLower.contains("status=")
            ) {
                score += 50
                evidence += findMatchingLogLines(logStrings, "rsn", "assoc", "auth", "status=", input.errorText)
            }
            if (allTextLower.contains("not found") && (allTextLower.contains("ssid") || allTextLower.contains("ap"))) {
                score += 30
                evidence += "Target AP not seen on 2.4 GHz channels 1..13"
            }
            if (score >= 30) {
                candidates += DiagnosedCause(
                    id = "router_channel_security",
                    title = "Router channel, 5 GHz band, or WPA2 security incompatibility",
                    likelihood = scoreToLikelihood(score),
                    likelihoodScore = score,
                    suggestedFix = "Ensure the router broadcasts a 2.4 GHz SSID (Channels 1–13) with WPA2-PSK (AES/CCMP) or Open security (disable mandatory WPA3-SAE or 5 GHz-only).",
                    evidence = cleanEvidence(evidence, listOf(input.errorText)),
                )
            }
        }

        // 10. Calibration / RXDC / BBP convergence failure (Wi-Fi domain only)
        if (isWifiDomain && !hasUsbDetachEvidence) {
            var score = 0
            val evidence = mutableListOf<String>()
            if (itemLower.contains("cal") || itemLower.contains("rxdc") || itemLower.contains("bbp") || itemLower.contains("rf")) {
                score += 45
                evidence += findMatchingLogLines(logStrings, "cal", "rxdc", "bbp", "tssi", "rf", input.errorText)
            }
            if (allTextLower.contains("converge") || allTextLower.contains("bbp159") || allTextLower.contains("mismatch")) {
                score += 40
                evidence += input.errorText
            }
            if (score >= 40) {
                candidates += DiagnosedCause(
                    id = "calibration_converge_fail",
                    title = "BBP / RF / RXDC hardware calibration failed to converge",
                    likelihood = scoreToLikelihood(score),
                    likelihoodScore = score,
                    suggestedFix = "Replug the MT7601U dongle to perform a clean analog power-on reset, ensure stable OTG voltage, and re-run Step 6 through Step 11.",
                    evidence = cleanEvidence(evidence, listOf(registerCounterSummary)),
                )
            }
        }

        // 11. DHCP / ARP / IPv4 Lease Timeout (Wi-Fi domain only)
        if (isWifiDomain) {
            var score = 0
            val evidence = mutableListOf<String>()
            if (allTextLower.contains("dhcp") || allTextLower.contains("arp") || allTextLower.contains("offer") || allTextLower.contains("nak")) {
                score += 55
                evidence += findMatchingLogLines(logStrings, "dhcp", "arp", "offer", "nak", input.errorText)
            }
            if (score >= 35) {
                candidates += DiagnosedCause(
                    id = "dhcp_arp_timeout",
                    title = "Router DHCP lease or ARP resolution timed out",
                    likelihood = scoreToLikelihood(score),
                    likelihoodScore = score,
                    suggestedFix = "Confirm your router's DHCP pool has available IPv4 addresses and keep TX/RX/A-MPDU aggregation OFF in Speed Debug.",
                    evidence = cleanEvidence(evidence, listOf(input.errorText)),
                )
            }
        }

        // 12. APK Install Permission / Signing Key / Pre-check / PackageInstaller Error (APK Install domain ONLY)
        if (isApkDomain) {
            val allowUnknownSourcesCause = when (input.canRequestPackageInstalls) {
                false -> true
                true -> false
                null -> allTextLower.contains("unknown app") ||
                    allTextLower.contains("install_packages") ||
                    allTextLower.contains("allow from this source")
            }
            if (allowUnknownSourcesCause) {
                candidates += DiagnosedCause(
                    id = "apk_install_permission",
                    title = "App installation blocked or missing 'Install unknown apps' permission",
                    likelihood = CauseLikelihood.HIGH,
                    likelihoodScore = 95,
                    suggestedFix = "Enable 'Allow from this source' for USB Switcher when Android prompts, then tap Install APK again.",
                    evidence = cleanEvidence(
                        listOfNotNull(input.canRequestPackageInstalls?.let { "canRequestPackageInstalls=$it" }, input.errorText),
                        listOf(input.errorText),
                    ),
                )
            }
            if (allTextLower.contains("different key") ||
                allTextLower.contains("uninstall once") ||
                allTextLower.contains("signing") ||
                allTextLower.contains("status_failure_conflict")
            ) {
                candidates += DiagnosedCause(
                    id = "apk_signing_key_mismatch",
                    title = "Signed with a different key. Uninstall once, then install; later updates work in-app",
                    likelihood = CauseLikelihood.HIGH,
                    likelihoodScore = 98,
                    suggestedFix = "Uninstall the current USB Switcher build once, then install the release APK from tohid2025-cell/Wifi-.",
                    evidence = listOf(input.errorText),
                )
            }
            if (allTextLower.contains("downgrade") ||
                (allTextLower.contains("version") && allTextLower.contains("not newer")) ||
                allTextLower.contains("versioncode")
            ) {
                candidates += DiagnosedCause(
                    id = "apk_version_not_newer",
                    title = "Downloaded APK versionCode is not newer than installed build",
                    likelihood = CauseLikelihood.HIGH,
                    likelihoodScore = 90,
                    suggestedFix = "Check tohid2025-cell/Wifi- releases for a higher versionCode APK.",
                    evidence = listOf(input.errorText),
                )
            }
            if (allTextLower.contains("sha-256") ||
                allTextLower.contains("size check failed") ||
                allTextLower.contains("status_failure_invalid") ||
                allTextLower.contains("corrupt")
            ) {
                candidates += DiagnosedCause(
                    id = "apk_corrupt_or_invalid",
                    title = "Downloaded APK failed integrity verification or appears corrupt",
                    likelihood = CauseLikelihood.HIGH,
                    likelihoodScore = 88,
                    suggestedFix = "Re-download the release APK over a stable connection.",
                    evidence = listOf(input.errorText),
                )
            }
            if (allTextLower.contains("storage") || allTextLower.contains("status_failure_storage")) {
                candidates += DiagnosedCause(
                    id = "apk_insufficient_storage",
                    title = "Not enough free internal storage to install APK",
                    likelihood = CauseLikelihood.HIGH,
                    likelihoodScore = 84,
                    suggestedFix = "Free at least 50 MB of internal storage and retry.",
                    evidence = listOf(input.errorText),
                )
            }
            if (allTextLower.contains("incompatible") || allTextLower.contains("status_failure_incompatible")) {
                candidates += DiagnosedCause(
                    id = "apk_incompatible_device",
                    title = "APK is incompatible with this device or Android version",
                    likelihood = CauseLikelihood.HIGH,
                    likelihoodScore = 82,
                    suggestedFix = "Check minimum Android 7.0+ and ABI compatibility.",
                    evidence = listOf(input.errorText),
                )
            }
            if (allTextLower.contains("status_failure_blocked") || allTextLower.contains("blocked")) {
                candidates += DiagnosedCause(
                    id = "apk_install_blocked",
                    title = "Installation blocked by Play Protect or device policy",
                    likelihood = CauseLikelihood.HIGH,
                    likelihoodScore = 80,
                    suggestedFix = "Check Android security prompts or install via 'Open Release in Browser'.",
                    evidence = listOf(input.errorText),
                )
            }
            if (allTextLower.contains("status_failure_aborted") || allTextLower.contains("aborted") || allTextLower.contains("cancel")) {
                candidates += DiagnosedCause(
                    id = "apk_install_aborted",
                    title = "Installation was cancelled by user or system",
                    likelihood = CauseLikelihood.MEDIUM,
                    likelihoodScore = 50,
                    suggestedFix = "Tap Install APK again and confirm Update when prompted.",
                    evidence = listOf(input.errorText),
                )
            }
        }

        // 13. USB Permission / Unsupported Chip / Stage-1 Stub (Stage-1 or Wi-Fi domain)
        if (isStage1Domain || isWifiDomain) {
            var score = 0
            val evidence = mutableListOf<String>()
            if (allTextLower.contains("permission denied") || allTextLower.contains("usb permission")) {
                score += 80
                evidence += input.errorText
            }
            if (allTextLower.contains("0bda:f179") || allTextLower.contains("stage-1") || allTextLower.contains("not yet supported") || allTextLower.contains("endpoint")) {
                score += 65
                evidence += findMatchingLogLines(logStrings, "0bda:f179", "stage-1", "endpoint", "supported", input.errorText)
            }
            if (score >= 35) {
                candidates += DiagnosedCause(
                    id = "usb_permission_or_unsupported_chip",
                    title = if (allTextLower.contains("permission denied")) {
                        "Android USB Host permission denied"
                    } else {
                        "Chipset only has Stage-1 stub or lacks a full driver in this app"
                    },
                    likelihood = scoreToLikelihood(score),
                    likelihoodScore = score,
                    suggestedFix = if (allTextLower.contains("permission denied")) {
                        "Unplug and replug the USB device, then tap OK on Android's USB access permission popup."
                    } else {
                        "Open Advanced -> Dongle Info to inspect the detected chip ID, endpoints, and exact missing driver/firmware components."
                    },
                    evidence = cleanEvidence(evidence, listOf(input.errorText)),
                )
            }
        }

        // Domain-scoped fallbacks when no specific signature matched
        if (candidates.isEmpty()) {
            when (domain) {
                DiagnosticDomain.UPDATE_CHECK -> {
                    candidates += DiagnosedCause(
                        id = "github_http_or_release_error",
                        title = "GitHub Releases API returned an error or no reachable release metadata",
                        likelihood = CauseLikelihood.HIGH,
                        likelihoodScore = 65,
                        suggestedFix = "Confirm active internet access, verify github.com is reachable without a blocking firewall, and retry checking for updates.",
                        evidence = cleanEvidence(listOf(input.errorText), listOf(registerCounterSummary)),
                    )
                    candidates += DiagnosedCause(
                        id = "no_internet",
                        title = "Temporary network or TLS interruption while contacting GitHub",
                        likelihood = CauseLikelihood.MEDIUM,
                        likelihoodScore = 40,
                        suggestedFix = "Switch between Wi-Fi and mobile data or retry in a few seconds.",
                        evidence = listOf(input.errorText),
                    )
                }
                DiagnosticDomain.APK_INSTALL -> {
                    candidates += DiagnosedCause(
                        id = "apk_download_or_installer_error",
                        title = "Update APK download or Android installer failed",
                        likelihood = CauseLikelihood.HIGH,
                        likelihoodScore = 65,
                        suggestedFix = "Verify internet connectivity and free storage space, or tap Open Release in Browser to download the APK manually.",
                        evidence = cleanEvidence(listOf(input.errorText), listOf(registerCounterSummary)),
                    )
                }
                DiagnosticDomain.USB_STAGE1 -> {
                    candidates += DiagnosedCause(
                        id = "usb_stage1_probe_error",
                        title = "Stage-1 USB descriptor or vendor control read failed",
                        likelihood = CauseLikelihood.HIGH,
                        likelihoodScore = 60,
                        suggestedFix = "Unplug and replug the USB dongle, grant USB permission when prompted, and tap Run Stage-1 Probe again.",
                        evidence = cleanEvidence(listOf(input.errorText), listOf(registerCounterSummary)),
                    )
                }
                else -> {
                    candidates += DiagnosedCause(
                        id = "transient_usb_state",
                        title = "Transient USB hardware or protocol state mismatch",
                        likelihood = CauseLikelihood.HIGH,
                        likelihoodScore = 60,
                        suggestedFix = "Unplug the USB adapter for 3 seconds, replug it cleanly, tap Refresh, and retry ${input.failingItem}.",
                        evidence = cleanEvidence(
                            findMatchingLogLines(logStrings, "error", "fail", "warn"),
                            listOf(input.errorText, registerCounterSummary),
                        ),
                    )
                    candidates += DiagnosedCause(
                        id = "usb_cable_power_fallback",
                        title = "USB OTG cable contact or power supply drop",
                        likelihood = CauseLikelihood.MEDIUM,
                        likelihoodScore = 40,
                        suggestedFix = "Inspect the OTG adapter and try a shorter or externally powered OTG cable.",
                        evidence = listOf(registerCounterSummary),
                    )
                    candidates += DiagnosedCause(
                        id = "environment_interference",
                        title = "RF environment or router compatibility condition",
                        likelihood = CauseLikelihood.LOW,
                        likelihoodScore = 20,
                        suggestedFix = "Verify router 2.4 GHz WPA2-PSK (AES) or Open mode, or tap Copy Summary to inspect detailed logs.",
                        evidence = listOf("Item=${input.failingItem}"),
                    )
                }
            }
        }

        val sorted = candidates
            .distinctBy { it.id }
            .sortedWith(compareByDescending<DiagnosedCause> { it.likelihoodScore }.thenBy { it.id })

        return FailureDiagnosticsReport(
            failingItem = input.failingItem,
            errorText = input.errorText,
            registerCounterSummary = registerCounterSummary,
            rankedCauses = sorted,
        )
    }

    private fun scoreToLikelihood(score: Int): CauseLikelihood = when {
        score >= 55 -> CauseLikelihood.HIGH
        score >= 35 -> CauseLikelihood.MEDIUM
        else -> CauseLikelihood.LOW
    }

    private fun findMatchingLogLines(logLines: List<String>, vararg needles: String): List<String> {
        if (logLines.isEmpty()) return emptyList()
        val matched = mutableListOf<String>()
        for (line in logLines.asReversed()) {
            val lower = line.lowercase(Locale.US)
            if (needles.any { needle -> needle.isNotBlank() && lower.contains(needle.lowercase(Locale.US)) }) {
                matched += line
                if (matched.size >= 3) break
            }
        }
        return matched
    }

    private fun cleanEvidence(primary: List<String>, fallback: List<String>): List<String> {
        val cleaned = primary.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(3)
        return if (cleaned.isNotEmpty()) {
            cleaned
        } else {
            fallback.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(2)
        }
    }
}
