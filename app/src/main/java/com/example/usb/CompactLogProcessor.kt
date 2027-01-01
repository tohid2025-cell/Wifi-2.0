package com.example.usb

/**
 * Formats 5-line step summaries and compacts verbose Steps 1-6 USB logs for live UI,
 * "Last 40", and Copy actions, while allowing full raw USB traces to be preserved
 * separately for Save .txt.
 */
object StepLogFormatter {

    private val STEP_SUMMARY_TITLE_REGEX = Regex("""^=== STEP \d+[a-z0-9+]* SUMMARY:""")

    fun formatFiveLineStepSummary(
        step: Int,
        passed: Boolean,
        keyLine2: String,
        keyLine3: String,
        statusLine4: String,
        errorCode: String,
    ): Pair<String, String> {
        val status = if (passed) "PASS" else "FAIL"
        val title = "=== STEP $step SUMMARY: $status ==="
        val detail = listOf(keyLine2, keyLine3, statusLine4, "Error: $errorCode")
            .joinToString("\n")
        return title to detail
    }

    fun buildCopySummaryText(
        logs: List<LogEntry>,
        runAllState: RunAllState,
        maxLines: Int = 80,
        passiveScanResult: Mt7601uPassiveScanResult? = null,
        activeScanResult: Mt7601uActiveScanResult? = null,
        openAuthAssocResult: Mt7601uOpenAuthAssocResult? = null,
        wpa2HandshakeResult: Mt7601uWpa2HandshakeResult? = null,
        wpa2CompleteResult: Mt7601uWpa2CompleteResult? = null,
        dhcpResult: Mt7601uDhcpResult? = null,
        dhcpPingResult: Mt7601uDhcpPingResult? = null,
        sessionResult: Mt7601uSessionResult? = null,
        vpnResult: Mt7601uVpnResult? = null,
        failureDiagnosticsReport: FailureDiagnosticsReport? = null,
        lastExitNotice: ExitReasonNotice? = null,
        dongleMacState: DongleMacUiState? = null,
    ): String {
        if (logs.isEmpty() && runAllState.failedSummary5Lines.isNullOrBlank() && sessionResult == null && vpnResult == null && failureDiagnosticsReport == null && lastExitNotice == null && dongleMacState == null) return ""

        val runStartIdx = logs.indexOfLast {
            it.level == LogLevel.STEP && (
                it.title.startsWith("RUN ALL started") ||
                    it.title.startsWith("Step 17b:") ||
                    it.title.startsWith("Step 17a:") ||
                    it.title.startsWith("Step 16b+16c:") ||
                    it.title.startsWith("Step 16a:") ||
                    it.title.startsWith("Step 15c:") ||
                    it.title.startsWith("Step 15b:") ||
                    it.title.startsWith("Step 14:") ||
                    it.title.startsWith("Step 13:") ||
                    it.title.startsWith("Step 12:") ||
                    it.title.startsWith("Step 11:") ||
                    it.title.startsWith("Step 10:") ||
                    it.title.startsWith("Step 9:") ||
                    it.title.startsWith("Step 8:") ||
                    it.title.startsWith("Step 7:") ||
                    it.title.startsWith("Step 6:") ||
                    it.title.startsWith("Step 5:") ||
                    it.title.startsWith("Step 4:") ||
                    it.title.startsWith("Step 3: Uploading firmware") ||
                    it.title.startsWith("Step 3 (DIAGNOSTIC") ||
                    it.title.startsWith("Step 3 (SPLIT TEST") ||
                    it.title.startsWith("Step 2.1:") ||
                    it.title.startsWith("Step 1:")
                )
        }.takeIf { it >= 0 } ?: 0

        val currentRunLogs = if (logs.isEmpty()) emptyList() else logs.subList(runStartIdx, logs.size)
        val outLines = mutableListOf<String>()

        if (dongleMacState != null) {
            outLines += DongleMacManager.formatSummaryLine(dongleMacState)
        }

        if (lastExitNotice != null) {
            outLines += "=== PREVIOUS EXIT REASON ==="
            lastExitNotice.formatCopyDetails().lineSequence()
                .map { it.trimEnd() }
                .filter { it.isNotBlank() }
                .forEach { outLines += it }
        }

        if (runAllState.failedStep != null) {
            val stepSummary = runAllState.stepStatuses.mapIndexed { idx, status ->
                val short = when (status) {
                    StepRunStatus.PASS -> "PASS"
                    StepRunStatus.FAIL -> "FAIL"
                    StepRunStatus.RUNNING -> "RUN"
                    StepRunStatus.SKIPPED -> "SKIP"
                    StepRunStatus.PENDING -> "WAIT"
                }
                "${idx + 1}:$short"
            }.joinToString(" ")
            val s15bPart = runAllState.step15bStatus?.let { s ->
                val short = when (s) {
                    StepRunStatus.PASS -> "PASS"
                    StepRunStatus.FAIL -> "FAIL"
                    StepRunStatus.RUNNING -> "RUN"
                    StepRunStatus.SKIPPED -> "SKIP"
                    StepRunStatus.PENDING -> "WAIT"
                }
                " 15b:$short"
            }.orEmpty()
            val s15cPart = runAllState.step15cStatus?.let { s ->
                val short = when (s) {
                    StepRunStatus.PASS -> "PASS"
                    StepRunStatus.FAIL -> "FAIL"
                    StepRunStatus.RUNNING -> "RUN"
                    StepRunStatus.SKIPPED -> "SKIP"
                    StepRunStatus.PENDING -> "WAIT"
                }
                " 15c:$short"
            }.orEmpty()
            val s16aPart = runAllState.step16aStatus?.let { s ->
                val short = when (s) {
                    StepRunStatus.PASS -> "PASS"
                    StepRunStatus.FAIL -> "FAIL"
                    StepRunStatus.RUNNING -> "RUN"
                    StepRunStatus.SKIPPED -> "SKIP"
                    StepRunStatus.PENDING -> "WAIT"
                }
                " 16a:$short"
            }.orEmpty()
            val s16bcPart = runAllState.step16bcStatus?.let { s ->
                val short = when (s) {
                    StepRunStatus.PASS -> "PASS"
                    StepRunStatus.FAIL -> "FAIL"
                    StepRunStatus.RUNNING -> "RUN"
                    StepRunStatus.SKIPPED -> "SKIP"
                    StepRunStatus.PENDING -> "WAIT"
                }
                " 16b+16c:$short"
            }.orEmpty()
            val macStr = runAllState.macAddress ?: "N/A"
            val r0Str = runAllState.bbpR0Byte?.let { "0x%02X".format(it) } ?: "N/A"
            outLines += "Final: $stepSummary$s15bPart$s15cPart$s16aPart$s16bcPart | MAC=$macStr | BBP R0=$r0Str"
        }

        val latestSummaryEntry = currentRunLogs.lastOrNull { STEP_SUMMARY_TITLE_REGEX.containsMatchIn(it.title) }
            ?: logs.lastOrNull { STEP_SUMMARY_TITLE_REGEX.containsMatchIn(it.title) }

        val summaryLines = when {
            runAllState.failedStep != null && !runAllState.failedSummary5Lines.isNullOrBlank() -> {
                runAllState.failedSummary5Lines.lineSequence()
                    .map { it.trimEnd() }
                    .filter { it.isNotBlank() }
                    .toList()
            }
            latestSummaryEntry != null -> {
                buildList {
                    add(latestSummaryEntry.title)
                    latestSummaryEntry.detail?.lineSequence()
                        ?.map { it.trimEnd() }
                        ?.filter { it.isNotBlank() }
                        ?.forEach { add(it) }
                }
            }
            else -> emptyList()
        }
        outLines += summaryLines

        val isStep12Context = passiveScanResult != null && (
            latestSummaryEntry?.title?.contains("STEP 12 SUMMARY") == true ||
                runAllState.allPassed ||
                runAllState.failedStep == 12
            )
        if (isStep12Context && passiveScanResult != null) {
            if (passiveScanResult.networks.isNotEmpty()) {
                if (outLines.size < maxLines) {
                    val label = if (passiveScanResult.failed) {
                        "Networks found before failure (${passiveScanResult.networks.size}):"
                    } else {
                        "Networks (${passiveScanResult.networks.size}):"
                    }
                    outLines += label
                }
                for (net in passiveScanResult.networks) {
                    if (outLines.size >= maxLines) break
                    outLines += "  ${net.formattedLine()}"
                }
            } else if (passiveScanResult.totalFrames > 0 && !passiveScanResult.firstFrameHex64.isNullOrBlank()) {
                if (outLines.size < maxLines) {
                    outLines += "Frames=${passiveScanResult.totalFrames}, Beacons=0 | Hex64: ${passiveScanResult.firstFrameHex64}"
                }
            }
        }

        val isStep13Context = activeScanResult != null && (
            latestSummaryEntry?.title?.contains("STEP 13 SUMMARY") == true ||
                runAllState.allPassed ||
                runAllState.failedStep == 13
            )
        if (isStep13Context && activeScanResult != null) {
            if (activeScanResult.responders.isNotEmpty()) {
                if (outLines.size < maxLines) {
                    val label = if (activeScanResult.failed) {
                        "Responders found before failure (${activeScanResult.responders.size}):"
                    } else {
                        "Responders (${activeScanResult.responders.size}):"
                    }
                    outLines += label
                }
                for (resp in activeScanResult.responders) {
                    if (outLines.size >= maxLines) break
                    outLines += "  ${resp.formattedLine()}"
                }
            } else if (activeScanResult.totalFrames > 0 && !activeScanResult.firstFrameHex64.isNullOrBlank()) {
                if (outLines.size < maxLines) {
                    outLines += "Probes=${activeScanResult.probesSentTotal}, Frames=${activeScanResult.totalFrames}, ProbeResp=0 | Hex64: ${activeScanResult.firstFrameHex64}"
                }
            }
        }

        val isStep14Context = openAuthAssocResult != null && (
            latestSummaryEntry?.title?.contains("STEP 14 SUMMARY") == true ||
                runAllState.allPassed ||
                runAllState.failedStep == 14
            )
        if (isStep14Context && openAuthAssocResult != null) {
            if (outLines.size < maxLines) {
                val apDesc = if (openAuthAssocResult.apFound) {
                    "${openAuthAssocResult.targetSsid} | ${openAuthAssocResult.apBssid ?: "N/A"} | ch ${openAuthAssocResult.apChannel ?: "?"} | ${openAuthAssocResult.apRssiDbm ?: "?"} dBm"
                } else {
                    "\"${openAuthAssocResult.targetSsid}\" NOT FOUND"
                }
                outLines += "AP: $apDesc"
            }
            if (!openAuthAssocResult.apFound && outLines.size < maxLines) {
                if (openAuthAssocResult.seenAps.isEmpty()) {
                    outLines += "Seen APs (0): none"
                } else {
                    outLines += "Seen APs (${openAuthAssocResult.seenAps.size}):"
                    for (ap in openAuthAssocResult.seenAps) {
                        if (outLines.size >= maxLines) break
                        outLines += "  ${ap.formattedQuotedLine()}"
                    }
                }
            }
            if (outLines.size < maxLines) {
                val authStr = openAuthAssocResult.authStatusCode?.toString() ?: "N/A"
                val assocStr = openAuthAssocResult.assocStatusCode?.toString() ?: "N/A"
                val aidStr = openAuthAssocResult.assocAid?.toString() ?: "N/A"
                outLines += "Auth status=$authStr (tries=${openAuthAssocResult.authTries}) | Assoc status=$assocStr AID=$aidStr (tries=${openAuthAssocResult.assocTries}) | Deauth=${openAuthAssocResult.deauthSent}"
            }
            if (outLines.size < maxLines) {
                val txStatSummary = if (openAuthAssocResult.txStatEntries.isEmpty()) {
                    "none"
                } else {
                    openAuthAssocResult.txStatEntries.joinToString("; ") { it.formattedShort() }
                }
                outLines += "TX_STAT: $txStatSummary"
            }
            if (!openAuthAssocResult.unexpectedResponseHex64.isNullOrBlank() && outLines.size < maxLines) {
                val label = openAuthAssocResult.unexpectedResponseLabel ?: "Unexpected response"
                outLines += "$label Hex64: ${openAuthAssocResult.unexpectedResponseHex64}"
            }
        }

        val isStep15bContext = wpa2HandshakeResult != null && (
            latestSummaryEntry?.title?.contains("STEP 15 SUMMARY") == true ||
                runAllState.step15bStatus == StepRunStatus.PASS ||
                runAllState.step15bStatus == StepRunStatus.FAIL ||
                runAllState.failedStep == 15
            )
        if (isStep15bContext && wpa2HandshakeResult != null) {
            if (outLines.size < maxLines) {
                val apDesc = if (wpa2HandshakeResult.apFound) {
                    "${wpa2HandshakeResult.targetSsid} | ${wpa2HandshakeResult.apBssid ?: "N/A"} | ch ${wpa2HandshakeResult.apChannel ?: "?"} | ${wpa2HandshakeResult.apRssiDbm ?: "?"} dBm"
                } else {
                    "\"${wpa2HandshakeResult.targetSsid}\" NOT FOUND"
                }
                outLines += "WPA2 AP: $apDesc"
            }
            if (!wpa2HandshakeResult.apFound && outLines.size < maxLines) {
                if (wpa2HandshakeResult.seenAps.isEmpty()) {
                    outLines += "Seen APs (0): none"
                } else {
                    outLines += "Seen APs (${wpa2HandshakeResult.seenAps.size}):"
                    for (ap in wpa2HandshakeResult.seenAps) {
                        if (outLines.size >= maxLines) break
                        outLines += "  ${ap.formattedQuotedLine()}"
                    }
                }
            }
            if (outLines.size < maxLines) {
                val rsnStr = wpa2HandshakeResult.rsnSummary ?: if (wpa2HandshakeResult.rsnCheckPassed) "OK" else "FAIL"
                val authStr = wpa2HandshakeResult.authStatusCode?.toString() ?: "N/A"
                val assocStr = wpa2HandshakeResult.assocStatusCode?.toString() ?: "N/A"
                val aidStr = wpa2HandshakeResult.assocAid?.toString() ?: "N/A"
                outLines += "RSN: $rsnStr | Auth=$authStr (tries=${wpa2HandshakeResult.authTries}) | Assoc=$assocStr AID=$aidStr (tries=${wpa2HandshakeResult.assocTries})"
            }
            if (outLines.size < maxLines) {
                outLines += "EAPOL: M1=${if (wpa2HandshakeResult.m1Received) "yes" else "no"} | M2=${if (wpa2HandshakeResult.m2Sent) "yes" else "no"} (ack=${wpa2HandshakeResult.m2Acked}, tries=${wpa2HandshakeResult.m2Tries}) | M3=${if (wpa2HandshakeResult.m3Received) "yes" else "no"} | M3 MIC ${wpa2HandshakeResult.m3MicStatus}"
            }
            if (outLines.size < maxLines) {
                val txStatSummary = if (wpa2HandshakeResult.txStatEntries.isEmpty()) {
                    "none"
                } else {
                    wpa2HandshakeResult.txStatEntries.joinToString("; ") { it.formattedShort() }
                }
                outLines += "WPA2 TX_STAT: $txStatSummary"
            }
            if (!wpa2HandshakeResult.unexpectedResponseHex64.isNullOrBlank() && outLines.size < maxLines) {
                val label = wpa2HandshakeResult.unexpectedResponseLabel ?: "Unexpected frame"
                outLines += "$label Hex64: ${wpa2HandshakeResult.unexpectedResponseHex64}"
            }
        } else if (runAllState.step15bStatus == StepRunStatus.SKIPPED && !runAllState.step15bNote.isNullOrBlank() && outLines.size < maxLines) {
            outLines += runAllState.step15bNote
        }

        val isStep15cContext = wpa2CompleteResult != null && (
            latestSummaryEntry?.title?.contains("STEP 15c SUMMARY") == true ||
                runAllState.step15cStatus == StepRunStatus.PASS ||
                runAllState.step15cStatus == StepRunStatus.FAIL ||
                runAllState.failedStep == 16
            )
        if (isStep15cContext && wpa2CompleteResult != null) {
            if (outLines.size < maxLines) {
                val apDesc = if (wpa2CompleteResult.apFound) {
                    "${wpa2CompleteResult.targetSsid} | ${wpa2CompleteResult.apBssid ?: "N/A"} | ch ${wpa2CompleteResult.apChannel ?: "?"} | ${wpa2CompleteResult.apRssiDbm ?: "?"} dBm"
                } else {
                    "\"${wpa2CompleteResult.targetSsid}\" NOT FOUND"
                }
                outLines += "15c AP: $apDesc"
            }
            if (!wpa2CompleteResult.apFound && outLines.size < maxLines) {
                if (wpa2CompleteResult.seenAps.isEmpty()) {
                    outLines += "Seen APs (0): none"
                } else {
                    outLines += "Seen APs (${wpa2CompleteResult.seenAps.size}):"
                    for (ap in wpa2CompleteResult.seenAps) {
                        if (outLines.size >= maxLines) break
                        outLines += "  ${ap.formattedQuotedLine()}"
                    }
                }
            }
            if (outLines.size < maxLines) {
                val gtkDesc = if (wpa2CompleteResult.gtkInstalled) {
                    "yes(id=${wpa2CompleteResult.gtkKeyId ?: "?"},${wpa2CompleteResult.gtkCipherLabel ?: "?"})"
                } else {
                    "no"
                }
                outLines += "15c M4=${if (wpa2CompleteResult.m4Sent) "yes" else "no"}(ack=${wpa2CompleteResult.m4Acked}) | PTK=${if (wpa2CompleteResult.ptkInstalled) "yes" else "no"} | GTK=$gtkDesc | GroupM1=${if (wpa2CompleteResult.groupM1Received) "yes" else "no"}/M2=${if (wpa2CompleteResult.groupM2Sent) "yes" else "no"}"
            }
            if (outLines.size < maxLines) {
                val outcomeCategory = wpa2CompleteResult.arpOutcomeCategory.ifBlank {
                    if (wpa2CompleteResult.arpReplied) "decrypted reply OK" else "no RX data frames at all"
                }
                outLines += "15c Outcome: $outcomeCategory"
            }
            if (outLines.size < maxLines) {
                outLines += "15c KeyReadBack: WCID_ATTR(1)=[${wpa2CompleteResult.wcidAttr1ReadBack ?: "N/A"}] | SKEY_MODE(0)=[${wpa2CompleteResult.skeyModeReadBack ?: "N/A"}]"
            }
            if (outLines.size < maxLines) {
                val arpDesc = if (wpa2CompleteResult.arpReplied) {
                    "YES (${wpa2CompleteResult.arpReplyType ?: "DECRYPT=1"})"
                } else {
                    "not proven"
                }
                outLines += "15c ARP(${wpa2CompleteResult.clientIp} -> ${wpa2CompleteResult.routerIp}): sent=${wpa2CompleteResult.arpSentCount}/3 | reply=$arpDesc | totalRx=${wpa2CompleteResult.arpPhaseTotalRxFrames} data=${wpa2CompleteResult.arpPhaseDataFrames} prot=${wpa2CompleteResult.arpPhaseProtectedDataFrames} | KeysWiped=${wpa2CompleteResult.keysWiped} | Deauth=${wpa2CompleteResult.deauthSent}"
            }
            if (!wpa2CompleteResult.firstArpTxDump.isNullOrBlank() && outLines.size < maxLines) {
                outLines += "15c TX#1: ${wpa2CompleteResult.firstArpTxDump}"
            }
            if (outLines.size < maxLines) {
                if (wpa2CompleteResult.rxFlagLogs.isEmpty()) {
                    outLines += "15c RX flags: none"
                } else {
                    outLines += "15c RX flags (${wpa2CompleteResult.rxFlagLogs.size}):"
                    for (rxLine in wpa2CompleteResult.rxFlagLogs) {
                        if (outLines.size >= maxLines) break
                        outLines += "  $rxLine"
                    }
                }
            }
            if (wpa2CompleteResult.arpDataHeaderHexList.isNotEmpty() && outLines.size < maxLines) {
                outLines += "15c RX Data HDR24 (${wpa2CompleteResult.arpDataHeaderHexList.size}):"
                for (hdrLine in wpa2CompleteResult.arpDataHeaderHexList) {
                    if (outLines.size >= maxLines) break
                    outLines += "  $hdrLine"
                }
            }
            if (outLines.size < maxLines) {
                val txStatSummary = if (wpa2CompleteResult.txStatEntries.isEmpty()) {
                    "none"
                } else {
                    wpa2CompleteResult.txStatEntries.joinToString("; ") { it.formattedShort() }
                }
                outLines += "15c TX_STAT: $txStatSummary"
            }
        } else if (runAllState.step15cStatus == StepRunStatus.SKIPPED && !runAllState.step15cNote.isNullOrBlank() && outLines.size < maxLines) {
            outLines += runAllState.step15cNote
        }

        val isStep16aContext = dhcpResult != null && (
            latestSummaryEntry?.title?.contains("STEP 16a SUMMARY") == true ||
                runAllState.step16aStatus == StepRunStatus.PASS ||
                runAllState.step16aStatus == StepRunStatus.FAIL ||
                runAllState.failedStep == 17
            )
        if (isStep16aContext && dhcpResult != null) {
            if (outLines.size < maxLines) {
                val apDesc = if (dhcpResult.apFound) {
                    "${dhcpResult.targetSsid} | ${dhcpResult.apBssid ?: "N/A"} | ch ${dhcpResult.apChannel ?: "?"} | ${dhcpResult.apRssiDbm ?: "?"} dBm"
                } else {
                    "\"${dhcpResult.targetSsid}\" NOT FOUND"
                }
                outLines += "16a AP: $apDesc"
            }
            if (!dhcpResult.apFound && outLines.size < maxLines) {
                if (dhcpResult.seenAps.isEmpty()) {
                    outLines += "Seen APs (0): none"
                } else {
                    outLines += "Seen APs (${dhcpResult.seenAps.size}):"
                    for (ap in dhcpResult.seenAps) {
                        if (outLines.size >= maxLines) break
                        outLines += "  ${ap.formattedQuotedLine()}"
                    }
                }
            }
            if (outLines.size < maxLines) {
                outLines += "16a Outcome: ${dhcpResult.outcomeCategory}"
            }
            if (outLines.size < maxLines) {
                outLines += "16a DHCP: discover=${dhcpResult.discoverSentCount}/${Mt7601uDhcpClient.MAX_DISCOVER_TRIES} | xid=${dhcpResult.xidHex} | offer=${dhcpResult.offerReceived} (${dhcpResult.offerTransportType ?: "none"})"
            }
            if (outLines.size < maxLines) {
                outLines += "16a Offered: ip=${dhcpResult.offeredIp ?: "N/A"} | serverId=${dhcpResult.serverId ?: "N/A"} | mask=${dhcpResult.subnetMask ?: "N/A"} | router=${dhcpResult.routerIp ?: "N/A"} | dns=${dhcpResult.dnsServers ?: "N/A"} | lease=${dhcpResult.leaseTimeSec?.let { "${it}s" } ?: "N/A"}"
            }
            if (outLines.size < maxLines) {
                outLines += "16a RX: total=${dhcpResult.totalRxFrames} data=${dhcpResult.dataFrames} prot=${dhcpResult.protectedDataFrames} DECRYPT=${dhcpResult.decryptCount} ICVERR=${dhcpResult.icvErrCount} MICERR=${dhcpResult.micErrCount} | KeysWiped=${dhcpResult.keysWiped} | Deauth=${dhcpResult.deauthSent}"
            }
            if (outLines.size < maxLines) {
                if (dhcpResult.rxFlagLogs.isEmpty()) {
                    outLines += "16a RX flags: none"
                } else {
                    outLines += "16a RX flags (${dhcpResult.rxFlagLogs.size}):"
                    for (rxLine in dhcpResult.rxFlagLogs) {
                        if (outLines.size >= maxLines) break
                        outLines += "  $rxLine"
                    }
                }
            }
            if (outLines.size < maxLines) {
                val txStatSummary = if (dhcpResult.txStatEntries.isEmpty()) {
                    "none"
                } else {
                    dhcpResult.txStatEntries.joinToString("; ") { it.formattedShort() }
                }
                outLines += "16a TX_STAT: $txStatSummary"
            }
        } else if (runAllState.step16aStatus == StepRunStatus.SKIPPED && !runAllState.step16aNote.isNullOrBlank() && outLines.size < maxLines) {
            outLines += runAllState.step16aNote
        }

        val isStep16bcContext = dhcpPingResult != null && (
            latestSummaryEntry?.title?.contains("STEP 16b+16c SUMMARY") == true ||
                runAllState.step16bcStatus == StepRunStatus.PASS ||
                runAllState.step16bcStatus == StepRunStatus.FAIL ||
                runAllState.failedStep == 18
            )
        if (isStep16bcContext && dhcpPingResult != null) {
            if (outLines.size < maxLines) {
                val apDesc = if (dhcpPingResult.apFound) {
                    "${dhcpPingResult.targetSsid} | ${dhcpPingResult.apBssid ?: "N/A"} | ch ${dhcpPingResult.apChannel ?: "?"} | ${dhcpPingResult.apRssiDbm ?: "?"} dBm"
                } else {
                    "\"${dhcpPingResult.targetSsid}\" NOT FOUND"
                }
                outLines += "16b+16c AP: $apDesc"
            }
            if (!dhcpPingResult.apFound && outLines.size < maxLines) {
                if (dhcpPingResult.seenAps.isEmpty()) {
                    outLines += "Seen APs (0): none"
                } else {
                    outLines += "Seen APs (${dhcpPingResult.seenAps.size}):"
                    for (ap in dhcpPingResult.seenAps) {
                        if (outLines.size >= maxLines) break
                        outLines += "  ${ap.formattedQuotedLine()}"
                    }
                }
            }
            if (outLines.size < maxLines) {
                val ackStr = when {
                    dhcpPingResult.dhcpAcked -> "yes"
                    dhcpPingResult.dhcpNakReceived -> "no (NAK${dhcpPingResult.nakMessage?.let { ": $it" } ?: ""})"
                    else -> "no"
                }
                outLines += "16b+16c DHCP ACK: $ackStr (req=${dhcpPingResult.requestSentCount}/${Mt7601uDhcpPingClient.MAX_REQUEST_TRIES}, discover=${dhcpPingResult.discoverSentCount}/${Mt7601uDhcpPingClient.MAX_DISCOVER_TRIES}, xid=${dhcpPingResult.xidHex})"
            }
            if (outLines.size < maxLines) {
                outLines += "16b+16c Lease: ip=${dhcpPingResult.leasedIp ?: "N/A"} | mask=${dhcpPingResult.subnetMask ?: "N/A"} | router=${dhcpPingResult.routerIp ?: "N/A"} | dns=${dhcpPingResult.dnsServers ?: "none"} | lease=${dhcpPingResult.leaseTimeSec?.let { "${it}s" } ?: "N/A"}"
            }
            if (outLines.size < maxLines) {
                val rttStr = if (dhcpPingResult.routerPingRttsMs.isEmpty()) {
                    "none"
                } else {
                    dhcpPingResult.routerPingRttsMs.joinToString(", ") { "${"%.1f".format(java.util.Locale.US, it)}ms" }
                }
                outLines += "16b+16c Router MAC=${dhcpPingResult.routerMac ?: "N/A"} (ARP sent=${dhcpPingResult.routerArpSentCount}) | Router Ping=${dhcpPingResult.routerPingReplies}/${dhcpPingResult.routerPingSent} (RTT=$rttStr)"
            }
            if (outLines.size < maxLines) {
                val pubDetail = if (dhcpPingResult.publicPingRttsMs.isEmpty()) {
                    dhcpPingResult.publicPingStatusNote ?: "no reply (router may have no internet)"
                } else {
                    dhcpPingResult.publicPingRttsMs.joinToString(", ") { "${"%.1f".format(java.util.Locale.US, it)}ms" }
                }
                outLines += "16b+16c Public Ping (8.8.8.8)=${dhcpPingResult.publicPingReplies}/${dhcpPingResult.publicPingSent} ($pubDetail)"
            }
            if (outLines.size < maxLines) {
                outLines += "16b+16c TX=${dhcpPingResult.txDataFramesSent}/${dhcpPingResult.maxTxDataFramesCap} | Release=${dhcpPingResult.dhcpReleaseSent} | KeysWiped=${dhcpPingResult.keysWiped} | Deauth=${dhcpPingResult.deauthSent}"
            }
            if (outLines.size < maxLines) {
                outLines += "16b+16c RX: total=${dhcpPingResult.totalRxFrames} data=${dhcpPingResult.dataFrames} prot=${dhcpPingResult.protectedDataFrames} DECRYPT=${dhcpPingResult.decryptCount} ICVERR=${dhcpPingResult.icvErrCount} MICERR=${dhcpPingResult.micErrCount}"
            }
            if (outLines.size < maxLines) {
                if (dhcpPingResult.rxFlagLogs.isEmpty()) {
                    outLines += "16b+16c RX flags: none"
                } else {
                    outLines += "16b+16c RX flags (${dhcpPingResult.rxFlagLogs.size}):"
                    for (rxLine in dhcpPingResult.rxFlagLogs) {
                        if (outLines.size >= maxLines) break
                        outLines += "  $rxLine"
                    }
                }
            }
            if (outLines.size < maxLines) {
                val txStatSummary = if (dhcpPingResult.txStatEntries.isEmpty()) {
                    "none"
                } else {
                    dhcpPingResult.txStatEntries.joinToString("; ") { it.formattedShort() }
                }
                outLines += "16b+16c TX_STAT: $txStatSummary"
            }
        } else if (runAllState.step16bcStatus == StepRunStatus.SKIPPED && !runAllState.step16bcNote.isNullOrBlank() && outLines.size < maxLines) {
            outLines += runAllState.step16bcNote
        }

        val isStep17aContext = sessionResult != null && (
            latestSummaryEntry?.title?.contains("STEP 17a SUMMARY") == true ||
                currentRunLogs.any { it.title.startsWith("Step 17a:") } ||
                latestSummaryEntry == null
            )
        if (isStep17aContext && sessionResult != null) {
            val macCtrlHex = "0x%08X".format(sessionResult.macSysCtrlFinal)
            val routerRttStr = if (sessionResult.routerPingRttsMs.isEmpty()) {
                "none"
            } else {
                val minMs = sessionResult.routerPingRttsMs.minOrNull() ?: 0.0
                val avgMs = sessionResult.routerPingRttsMs.average()
                val maxMs = sessionResult.routerPingRttsMs.maxOrNull() ?: 0.0
                "min/avg/max=${"%.1f".format(java.util.Locale.US, minMs)}/${"%.1f".format(java.util.Locale.US, avgMs)}/${"%.1f".format(java.util.Locale.US, maxMs)}ms"
            }
            val publicRttStr = if (sessionResult.publicPingRttsMs.isEmpty()) {
                sessionResult.publicPingNote ?: "no reply"
            } else {
                val minMs = sessionResult.publicPingRttsMs.minOrNull() ?: 0.0
                val avgMs = sessionResult.publicPingRttsMs.average()
                val maxMs = sessionResult.publicPingRttsMs.maxOrNull() ?: 0.0
                "min/avg/max=${"%.1f".format(java.util.Locale.US, minMs)}/${"%.1f".format(java.util.Locale.US, avgMs)}/${"%.1f".format(java.util.Locale.US, maxMs)}ms"
            }
            val routerLossPct = if (sessionResult.routerPingSent > 0) {
                ((sessionResult.routerPingSent - sessionResult.routerPingReplies) * 100) / sessionResult.routerPingSent
            } else {
                100
            }
            val publicLossPct = if (sessionResult.publicPingSent > 0) {
                ((sessionResult.publicPingSent - sessionResult.publicPingReplies) * 100) / sessionResult.publicPingSent
            } else {
                100
            }
            val reportLines = listOf(
                "17a AP: ${sessionResult.targetSsid} | BSSID=${sessionResult.apBssid ?: "N/A"} | ch=${sessionResult.apChannel ?: "?"} | IP=${sessionResult.leasedIp ?: "N/A"} | Router=${sessionResult.routerIp ?: "N/A"} (${sessionResult.routerMac ?: "N/A"})",
                "17a Link 60s stayed up: ${if (sessionResult.linkStayedUp60s) "yes" else "no"} (${sessionResult.uptimeSec}s uptime, total=${sessionResult.elapsedMs / 1000L}s, reconnects=${sessionResult.reconnectCount}, reason=${sessionResult.disconnectedReason})",
                "17a TX rate: final=${sessionResult.currentTxRateMbps} Mbps | ${sessionResult.txRateSummary}",
                "17a 1000B Router Ping: ${sessionResult.routerPingReplies}/${sessionResult.routerPingSent} (loss=$routerLossPct%, $routerRttStr)",
                "17a 1000B 8.8.8.8 Ping: ${sessionResult.publicPingReplies}/${sessionResult.publicPingSent} (loss=$publicLossPct%, $publicRttStr)",
                "17a UDP DNS (${sessionResult.dnsQueryDomain} -> ${sessionResult.dnsServerUsed ?: "none"}): ${sessionResult.dnsQueryResult}",
                "17a Keepalives sent: ${sessionResult.keepalivesSent} | ARP replies sent: ${sessionResult.arpRepliesSent} | DHCP renewals: ${sessionResult.dhcpRenewalsCompleted}",
                "17a Group-key rekeys handled: ${sessionResult.groupRekeysHandled} | Group-key frames DECRYPT=1 OK: ${sessionResult.groupFramesDecryptedOk}",
                "17a RX stats: total=${sessionResult.rxTotalFrames}, drops=${sessionResult.rxDropCount}, errors=${sessionResult.rxErrorCount} (${sessionResult.rxErrorDetails})",
                "17a Disconnect cleanup: Release=${sessionResult.dhcpReleaseSent} | KeysWiped=${sessionResult.keysWiped} | Deauth=${sessionResult.deauthSent} | MAC_SYS_CTRL=$macCtrlHex verifiedZero=${sessionResult.macSysCtrlVerifiedZero}",
            )
            for (line in reportLines) {
                if (outLines.size >= maxLines) break
                outLines += line
            }
        }

        val isStep17bContext = vpnResult != null && (
            latestSummaryEntry?.title?.contains("STEP 17b SUMMARY") == true ||
                currentRunLogs.any { it.title.startsWith("Step 17b:") } ||
                latestSummaryEntry == null
            )
        if (isStep17bContext && vpnResult != null) {
            val macCtrlHex = if (vpnResult.macSysCtrlFinal == -1) {
                "N/A"
            } else {
                "0x%08X".format(vpnResult.macSysCtrlFinal)
            }
            val vpnLines = listOf(
                "17b VPN started: ${if (vpnResult.vpnStarted) "yes" else "no"} | TUN=${vpnResult.tunAddress ?: "N/A"}/${vpnResult.prefixLength ?: "?"} | MTU=${vpnResult.mtu} | vpnUp=${vpnResult.vpnUptimeSec}s | sessionUp=${vpnResult.sessionUptimeSec}s | stopReason=${vpnResult.stopReason}",
                "17b Traffic: TX=${vpnResult.txPackets} pkts (${vpnResult.txBytes} B) | RX=${vpnResult.rxPackets} pkts (${vpnResult.rxBytes} B) | ARP probes=${vpnResult.arpRequestsSent}",
                "17b TX drops: sessionDown=${vpnResult.txDropSessionDown}, ipv6=${vpnResult.txDropIpv6}, other=${vpnResult.txDropOther}, queueFull=${vpnResult.txDropQueueFull}, arpTimeout=${vpnResult.txDropArpTimeout}",
                "17b RX drops: amsdu=${vpnResult.rxDropAmsdu}, ipv6=${vpnResult.rxDropIpv6}, other=${vpnResult.rxDropOther}, frameErr=${vpnResult.rxDropFrameErrors}",
                "17b Errors: rx=${vpnResult.rxErrors}, tx=${vpnResult.txErrors}",
                "17b Android VPN network: connected=${vpnResult.androidVpnConnected}, validated=${vpnResult.androidVpnValidated} (${vpnResult.androidVpnStatus})",
                "17b Cleanup: tunClosedFirst=${vpnResult.tunClosedFirst} | sessionClean=${vpnResult.sessionCleanDisconnect} | KeysWiped=${vpnResult.keysWiped} | MAC_SYS_CTRL=$macCtrlHex verifiedZero=${vpnResult.macSysCtrlVerifiedZero}",
            )
            for (line in vpnLines) {
                if (outLines.size >= maxLines) break
                outLines += line
            }
        }

        val warnOrErrorEntries = currentRunLogs.filter { entry ->
            (entry.level == LogLevel.WARN || entry.level == LogLevel.ERROR) &&
                !STEP_SUMMARY_TITLE_REGEX.containsMatchIn(entry.title) &&
                !entry.title.startsWith("RUN ALL STOPPED at Step ")
        }

        var truncatedEntries = 0
        for (idx in warnOrErrorEntries.indices) {
            val entry = warnOrErrorEntries[idx]
            val head = "[${entry.level.name}] ${entry.title}"
            val firstDetail = entry.detail
                ?.lineSequence()
                ?.map { it.trim() }
                ?.firstOrNull { it.isNotEmpty() }
            val block = if (firstDetail != null) listOf(head, "  $firstDetail") else listOf(head)
            val reserveForNotice = if (idx < warnOrErrorEntries.lastIndex) 1 else 0
            if (outLines.size + block.size + reserveForNotice > maxLines) {
                truncatedEntries = warnOrErrorEntries.size - idx
                break
            }
            outLines += block
        }

        if (truncatedEntries > 0 && outLines.size < maxLines) {
            outLines += "... (+$truncatedEntries more WARN/ERROR item(s))"
        }

        if (failureDiagnosticsReport != null) {
            val diagLines = failureDiagnosticsReport.formatForCopyReport()
                .lineSequence()
                .map { it.trimEnd() }
                .filter { it.isNotBlank() }
                .toList()
            if (diagLines.isNotEmpty()) {
                outLines += diagLines
            }
        }

        return outLines.take(maxOf(maxLines, outLines.size.coerceAtMost(maxLines + 25))).joinToString("\n")
    }
}

class CompactLogProcessor {

    private data class PendingRegVerify(
        val indexPrefix: String?,
        val loopIndex: Int?,
        val loopTotal: Int?,
        val regName: String,
        val displayName: String,
        val baseOffset: Int,
        val expectedHex: String,
        val rawDetails: MutableList<String> = mutableListOf(),
    )

    private data class PendingWrite32(
        val regName: String,
        val baseOffset: Int,
        val valueHex: String,
        val loSummary: String,
        val loRaw: String?,
    )

    private data class PendingChunk(
        val segment: String,
        val index: Int,
        val lenSummary: String,
        val dstHex: String,
        var bulkSummary: String = "?",
        var descIdx: String = "?",
        var ackSummary: String = "?",
        val rawDetails: MutableList<String> = mutableListOf(),
        val extraSnapshots: MutableList<Pair<String, String?>> = mutableListOf(),
        var hadErrorOrWarn: Boolean = false,
    )

    private data class PendingEfuseBlock(
        val blockIdx: Int,
        val addrHex: String,
        var kickPolls: Int = 0,
        var d0: String = "?",
        var d1: String = "?",
        var d2: String = "?",
        var d3: String = "?",
        val rawDetails: MutableList<String> = mutableListOf(),
        var readWords: Int = 0,
    )

    private data class PendingRetry(
        val key: String,
        val isWrite: Boolean,
        var count: Int = 0,
        var lastLine: String = "",
        var lastDetail: String? = null,
    )

    private data class PendingPollLoop(
        val key: String,
        var pollsSeen: Int = 0,
    )

    private var pendingRegVerify: PendingRegVerify? = null
    private var pendingWrite32: PendingWrite32? = null
    private var activeChunk: PendingChunk? = null
    private var completedChunkAwaitingLastCheck: PendingChunk? = null
    private var pendingEfuseBlock: PendingEfuseBlock? = null
    private var efuseBlocksDone: Int = 0
    private var pendingRetry: PendingRetry? = null
    private var pendingPollLoop: PendingPollLoop? = null

    fun reset() {
        pendingRegVerify = null
        pendingWrite32 = null
        activeChunk = null
        completedChunkAwaitingLastCheck = null
        pendingEfuseBlock = null
        efuseBlocksDone = 0
        pendingRetry = null
        pendingPollLoop = null
    }

    fun flush(emit: (LogLevel, String, String?) -> Unit) {
        flushCompletedChunk(isLast = false, emit = emit)
        flushActiveChunk(emit = emit)
        flushPendingWrite32(emit = emit)
        flushPendingRegVerify(emit = emit)
        flushPendingEfuseBlock(emit = emit)
        flushPendingRetry(finalOutcome = null, emit = emit)
        pendingPollLoop = null
    }

    fun process(
        level: LogLevel,
        title: String,
        detail: String?,
        emit: (LogLevel, String, String?) -> Unit,
    ) {
        // 1) Handle Step 6.6 "[07/43] (group) MT_TX_RTS_CFG (0x1344) <= 0x00092B20"
        STEP6_TABLE_HEADER_REGEX.matchEntire(title)?.let { m ->
            flushActiveChunk(emit)
            flushCompletedChunk(isLast = false, emit = emit)
            flushPendingWrite32(emit)
            flushPendingRegVerify(emit)
            val idx = m.groupValues[1].toInt()
            val total = m.groupValues[2].toInt()
            val regName = m.groupValues[4]
            val offset = m.groupValues[5].toInt(16)
            val valHex = m.groupValues[6]
            val display = regName.removePrefix("MT_")
            pendingRegVerify = PendingRegVerify(
                indexPrefix = "[%02d/%02d] ".format(idx, total),
                loopIndex = idx,
                loopTotal = total,
                regName = regName,
                displayName = display,
                baseOffset = offset,
                expectedHex = valHex,
            )
            return
        }

        // 2) Step 4 / Step 6.4 eFuse block tracking
        if (handleEfuseLog(level, title, detail, emit)) {
            return
        }

        // 3) Step 3 firmware chunk grouping ("ILM chunk #1: ...", "DLM chunk #1: ...")
        if (handleFirmwareChunkLog(level, title, detail, emit)) {
            return
        }

        // 4) Retry attempts ("controlTransfer IN: X attempt 1/10 -> ret=-1" or "WRITE ... attempt #1/10 failed -> ret=-1")
        if (handleRetryLog(level, title, detail, emit)) {
            return
        }

        // 5) Always preserve ERROR / WARN immediately (with raw USB detail!)
        if (level == LogLevel.ERROR || level == LogLevel.WARN) {
            // Check if this WARN is Step 6 READ-BACK DIFF
            READ_BACK_DIFF_REGEX.matchEntire(title)?.let { dm ->
                val activeVerify = pendingRegVerify
                if (activeVerify != null) {
                    activeVerify.rawDetails += title
                    val prefix = activeVerify.indexPrefix.orEmpty()
                    val combinedDetail = activeVerify.rawDetails.joinToString("\n").ifBlank { detail }
                    pendingRegVerify = null
                    emit(
                        LogLevel.WARN,
                        "%s%s 0x%04X <= %s DIFF (read=%s)".format(
                            prefix,
                            activeVerify.displayName,
                            activeVerify.baseOffset,
                            dm.groupValues[3],
                            dm.groupValues[4],
                        ),
                        combinedDetail,
                    )
                    return
                }
            }

            flushPendingWrite32(emit)
            flushPendingRegVerify(emit)
            flushPendingEfuseBlock(emit)
            if (title.contains("failed after") || title.contains("returned -")) {
                flushPendingRetry(finalOutcome = "FAIL", emit = emit)
            }
            emit(level, title, detail)
            return
        }

        // 6) Handle Step 6 write-verify completion lines (VERIFIED ... / [read-back])
        pendingRegVerify?.let { activeVerify ->
            if (handleWriteVerifyContinuation(activeVerify, level, title, detail, emit)) {
                return
            }
        }

        // 7) Handle VERIFIED / standalone read-back outside [NN/TT] loop (Step 6.5 DW0/DW1 & Step 6.7 USB_DMA_CFG)
        VERIFIED_REG_REGEX.matchEntire(title)?.let { m ->
            val regName = m.groupValues[1]
            val offset = m.groupValues[2].toInt(16)
            val valHex = m.groupValues[3]
            val pw = pendingWrite32
            if (pw != null && pw.baseOffset == offset) {
                pendingWrite32 = null
            }
            emit(
                LogLevel.INFO,
                "$regName 0x%04X <= $valHex OK".format(offset),
                null,
            )
            return
        }

        if (title.contains("[read-back]") && level == LogLevel.RX) {
            // Will be followed immediately by VERIFIED or READ-BACK DIFF
            pendingWrite32?.let { pw ->
                pendingWrite32 = null
                emit(LogLevel.TX, "${pw.regName} 0x%04X <= ${pw.valueHex} OK".format(pw.baseOffset), null)
            }
            return
        }

        // 8) Combine WRITE <REG>[lo] + WRITE <REG>[hi] into 1 line
        WRITE_LO_HI_REGEX.matchEntire(title)?.let { m ->
            val regName = m.groupValues[1]
            val part = m.groupValues[2]
            val addr = m.groupValues[3].toInt(16)
            val valHex = m.groupValues[4]
            val trySuffix = m.groupValues[5]
            if (trySuffix.isNotEmpty() && (pendingRetry?.count ?: 0) > 0) {
                flushPendingRetry(finalOutcome = "OK ($trySuffix)", emit = emit)
            }
            if (part == "lo") {
                flushPendingWrite32(emit)
                pendingWrite32 = PendingWrite32(
                    regName = regName,
                    baseOffset = addr,
                    valueHex = valHex,
                    loSummary = title,
                    loRaw = detail,
                )
                return
            } else {
                val pw = pendingWrite32
                if (pw != null && pw.baseOffset + 2 == addr) {
                    pendingWrite32 = null
                    emit(
                        LogLevel.TX,
                        "${pw.regName} 0x%04X <= ${pw.valueHex} OK".format(pw.baseOffset),
                        null,
                    )
                    return
                }
            }
        }

        // 9) Polling loops (MT_CMB_CTRL, MT_WPDMA_GLO_CFG, MT_MCU_COM_REG0)
        if (handlePollLoopLog(level, title, detail, emit)) {
            return
        }

        // 10) Standalone controlTransfer IN register reads -> 1 compact line (raw detail stripped in compact view)
        CONTROL_IN_REGEX.matchEntire(title)?.let { m ->
            flushPendingWrite32(emit)
            pendingRetry?.let { pr ->
                if (!pr.isWrite) {
                    flushPendingRetry(finalOutcome = "OK", emit = emit)
                }
            }
            val regName = m.groupValues[1]
            val offset = m.groupValues[2].toInt(16)
            val valHex = m.groupValues[3]
            emit(LogLevel.RX, "$regName 0x%04X => $valHex OK".format(offset), null)
            return
        }

        // Default pass-through
        flushPendingWrite32(emit)
        flushPendingRegVerify(emit)
        emit(level, title, detail)
    }

    private fun handleWriteVerifyContinuation(
        verify: PendingRegVerify,
        level: LogLevel,
        title: String,
        detail: String?,
        emit: (LogLevel, String, String?) -> Unit,
    ): Boolean {
        WRITE_LO_HI_REGEX.matchEntire(title)?.let { m ->
            val part = m.groupValues[2]
            val addr = m.groupValues[3].toInt(16)
            if ((part == "lo" && addr == verify.baseOffset) ||
                (part == "hi" && addr == verify.baseOffset + 2)
            ) {
                verify.rawDetails += "$title${detail?.let { " [$it]" } ?: ""}"
                return true
            }
        }
        if (level == LogLevel.RX && title.contains("[read-back]")) {
            verify.rawDetails += "$title${detail?.let { " [$it]" } ?: ""}"
            return true
        }
        VERIFIED_REG_REGEX.matchEntire(title)?.let { m ->
            val offset = m.groupValues[2].toInt(16)
            val valHex = m.groupValues[3]
            if (offset == verify.baseOffset) {
                val isFirstOrLast = verify.loopIndex == 1 ||
                    (verify.loopTotal != null && verify.loopIndex == verify.loopTotal)
                val outDetail = if (isFirstOrLast) verify.rawDetails.joinToString("\n").ifBlank { null } else null
                pendingRegVerify = null
                emit(
                    LogLevel.INFO,
                    "%s%s 0x%04X <= %s OK".format(
                        verify.indexPrefix.orEmpty(),
                        verify.displayName,
                        verify.baseOffset,
                        valHex,
                    ),
                    outDetail,
                )
                return true
            }
        }
        return false
    }

    private fun handleEfuseLog(
        level: LogLevel,
        title: String,
        detail: String?,
        emit: (LogLevel, String, String?) -> Unit,
    ): Boolean {
        if (title.startsWith("Step 4.4:") || title.startsWith("Step 6.4: Reading 256B EEPROM")) {
            flushPendingWrite32(emit)
            flushPendingEfuseBlock(emit)
            efuseBlocksDone = 0
            emit(level, title, detail)
            return true
        }

        EFUSE_DATA_REGEX.find(title)?.let { m ->
            val wordIdx = m.groupValues[1].toInt()
            val blkHex = m.groupValues[2]
            val eqVal = CONTROL_IN_VAL_REGEX.find(title)?.groupValues?.get(1) ?: "?"
            val blk = pendingEfuseBlock
            if (blk != null && blk.addrHex.equals(blkHex, ignoreCase = true)) {
                when (wordIdx) {
                    0 -> blk.d0 = eqVal
                    1 -> blk.d1 = eqVal
                    2 -> blk.d2 = eqVal
                    3 -> blk.d3 = eqVal
                }
                blk.readWords++
                blk.rawDetails += "$title${detail?.let { " [$it]" } ?: ""}"
                if (blk.readWords >= 4) {
                    val isEdge = blk.blockIdx == 1 || blk.blockIdx == 16
                    val outDetail = if (isEdge) blk.rawDetails.joinToString("\n") else null
                    emit(
                        LogLevel.RX,
                        "[%02d/16] eFuse 0x%s => %s %s %s %s (polls=%d) OK".format(
                            blk.blockIdx,
                            blk.addrHex,
                            blk.d0,
                            blk.d1,
                            blk.d2,
                            blk.d3,
                            blk.kickPolls.coerceAtLeast(1),
                        ),
                        outDetail,
                    )
                    pendingEfuseBlock = null
                    if (blk.blockIdx == 16) {
                        emit(
                            LogLevel.INFO,
                            "eFuse read summary: 16/16 blocks (256 B) OK",
                            null,
                        )
                    }
                }
                return true
            }
        }

        if (title.contains("MT_EFUSE_CTRL (blk 0x") && !title.contains("KICK cleared")) {
            val addrMatch = EFUSE_BLK_ADDR_REGEX.find(title)
            if (addrMatch != null) {
                val addrHex = addrMatch.groupValues[1]
                flushPendingEfuseBlock(emit)
                efuseBlocksDone++
                val blk = PendingEfuseBlock(
                    blockIdx = efuseBlocksDone,
                    addrHex = addrHex,
                )
                blk.rawDetails += "$title${detail?.let { " [$it]" } ?: ""}"
                pendingEfuseBlock = blk
                return true
            }
        }

        val blk = pendingEfuseBlock ?: return false
        if (title.contains("KICK addr=0x${blk.addrHex}", ignoreCase = true)) {
            blk.rawDetails += "$title${detail?.let { " [$it]" } ?: ""}"
            return true
        }
        if (title.contains("wait KICK=0 blk 0x${blk.addrHex}", ignoreCase = true)) {
            blk.kickPolls = blk.kickPolls.coerceAtLeast(1)
            blk.rawDetails += "$title${detail?.let { " [$it]" } ?: ""}"
            return true
        }
        if (title.contains("(blk 0x${blk.addrHex}) KICK cleared", ignoreCase = true)) {
            POLL_NUM_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull()?.let { p ->
                blk.kickPolls = p
            }
            blk.rawDetails += "$title${detail?.let { " [$it]" } ?: ""}"
            return true
        }
        return false
    }

    private fun handleFirmwareChunkLog(
        level: LogLevel,
        title: String,
        detail: String?,
        emit: (LogLevel, String, String?) -> Unit,
    ): Boolean {
        CHUNK_HEADER_REGEX.matchEntire(title)?.let { m ->
            flushPendingWrite32(emit)
            flushCompletedChunk(isLast = false, emit = emit)
            flushActiveChunk(emit)
            val seg = m.groupValues[1]
            val idx = m.groupValues[2].toInt()
            val lenInfo = m.groupValues[3]
            val dstHex = m.groupValues[4]
            activeChunk = PendingChunk(
                segment = seg,
                index = idx,
                lenSummary = lenInfo,
                dstHex = dstHex,
            ).apply {
                rawDetails += "$title${detail?.let { " [$it]" } ?: ""}"
            }
            return true
        }

        if (title.contains("segment uploaded")) {
            flushActiveChunk(emit)
            flushCompletedChunk(isLast = true, emit = emit)
            emit(level, title, detail)
            return true
        }

        val chunk = activeChunk ?: return false
        val isBoundaryEnd = level == LogLevel.STEP ||
            title.startsWith("Step 3.") ||
            title.startsWith("releaseInterface") ||
            title.startsWith("UsbDeviceConnection") ||
            title.startsWith("Firmware running")
        if (isBoundaryEnd) {
            flushActiveChunk(emit)
            flushCompletedChunk(isLast = true, emit = emit)
            return false
        }

        chunk.rawDetails += "$title${detail?.let { " [$it]" } ?: ""}"
        if (level == LogLevel.ERROR || level == LogLevel.WARN) {
            chunk.hadErrorOrWarn = true
            flushActiveChunk(emit)
            return false
        }

        when {
            title.contains("bulkTransfer OUT") || title.contains("UsbRequest OUT") -> {
                chunk.bulkSummary = title.substringAfter("-> ").trim()
            }
            title.contains("WRITE MT_TX_CPU_FROM_FCE_CPU_DESC_IDX") && title.contains("[lo]") -> {
                chunk.descIdx = title.substringAfter("val=").substringBefore(",").substringBefore(")").trim()
            }
            title.contains("POST_CHUNK1") -> {
                val postVal = CONTROL_IN_VAL_REGEX.find(title)?.groupValues?.get(1) ?: "?"
                val postName = title.substringAfter("POST_CHUNK1 ").substringBefore(" (").trim()
                chunk.extraSnapshots += postName to postVal
            }
            title.contains("BIT(31) ACK") -> {
                val pollNum = POLL_NUM_REGEX.find(title)?.groupValues?.get(1) ?: "1"
                chunk.ackSummary = "ACK(p$pollNum)"
                // Chunk complete: defer emission until next chunk or segment-uploaded so we know if it is the last chunk
                activeChunk = null
                completedChunkAwaitingLastCheck = chunk
            }
        }
        return true
    }

    private fun handleRetryLog(
        level: LogLevel,
        title: String,
        detail: String?,
        emit: (LogLevel, String, String?) -> Unit,
    ): Boolean {
        RETRY_REGEX.find(title)?.let { m ->
            val attempt = m.groupValues[1].toInt()
            val maxAttempts = m.groupValues[2].toInt()
            val key = title.substringBefore(" attempt").trim()
            if (attempt == 1) {
                flushPendingRetry(finalOutcome = null, emit = emit)
                pendingRetry = PendingRetry(
                    key = key,
                    isWrite = title.startsWith("WRITE "),
                    count = 1,
                    lastLine = title,
                    lastDetail = detail,
                )
                emit(level, title, detail)
            } else {
                val pr = pendingRetry
                if (pr != null && pr.key == key) {
                    pr.count = attempt
                    pr.lastLine = title
                    pr.lastDetail = detail
                    if (attempt == maxAttempts) {
                        // Last attempt; will be flushed with summary
                    }
                } else {
                    emit(level, title, detail)
                }
            }
            return true
        }
        return false
    }

    private fun handlePollLoopLog(
        level: LogLevel,
        title: String,
        detail: String?,
        emit: (LogLevel, String, String?) -> Unit,
    ): Boolean {
        POLL_IN_REGEX.matchEntire(title)?.let { m ->
            val reg = m.groupValues[1]
            val pollNum = m.groupValues[2].toInt()
            val offset = m.groupValues[3].toInt(16)
            val valHex = m.groupValues[4]
            if (pollNum == 1) {
                pendingPollLoop = PendingPollLoop(key = reg, pollsSeen = 1)
                emit(level, "$reg (poll #1) 0x%04X => $valHex".format(offset), detail)
            } else {
                val pl = pendingPollLoop
                if (pl != null && pl.key == reg) {
                    pl.pollsSeen = pollNum
                }
                if (reg == "MT_MCU_COM_REG0") {
                    emit(level, "$reg (poll #$pollNum) 0x%04X => $valHex".format(offset), detail)
                }
            }
            return true
        }

        if (title.startsWith("MT_CMB_CTRL (0x0020) =") && title.contains("ready")) {
            val pl = pendingPollLoop
            pendingPollLoop = null
            val pollNum = POLL_NUM_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            if (pollNum > 1) {
                emit(level, title, detail)
            }
            emit(LogLevel.INFO, "MT_CMB_CTRL poll summary: XTAL_RDY & PLL_LD ready in $pollNum poll(s)", null)
            return true
        }

        if (title.startsWith("READ MT_MCU_COM_REG0 (0x0730) =")) {
            pendingPollLoop = null
            val pollNum = POLL_NUM_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 1
            if (pollNum > 1) {
                emit(level, title, detail)
            }
            emit(LogLevel.INFO, "MT_MCU_COM_REG0 poll summary: COM_REG0=0x00000001 in $pollNum try(s)", null)
            return true
        }

        if (title.startsWith("MT_WPDMA_GLO_CFG") && pendingPollLoop?.key == "MT_WPDMA_GLO_CFG") {
            pendingPollLoop = null
        }

        return false
    }

    private fun flushCompletedChunk(isLast: Boolean, emit: (LogLevel, String, String?) -> Unit) {
        val chunk = completedChunkAwaitingLastCheck ?: return
        completedChunkAwaitingLastCheck = null
        val isEdge = chunk.index == 1 || isLast || chunk.hadErrorOrWarn
        val line = "[%s #%02d] dst=%s %s | bulk=%s | idx=%s | %s".format(
            chunk.segment,
            chunk.index,
            chunk.dstHex,
            chunk.lenSummary,
            chunk.bulkSummary,
            chunk.descIdx,
            chunk.ackSummary,
        )
        val outDetail = if (isEdge) chunk.rawDetails.joinToString("\n").ifBlank { null } else null
        emit(LogLevel.TX, line, outDetail)
        if (chunk.extraSnapshots.isNotEmpty()) {
            val snapText = chunk.extraSnapshots.joinToString(", ") { (k, v) -> "$k=$v" }
            emit(LogLevel.RX, "POST_CHUNK1: $snapText", null)
        }
    }

    private fun flushActiveChunk(emit: (LogLevel, String, String?) -> Unit) {
        val chunk = activeChunk ?: return
        activeChunk = null
        val line = "[%s #%02d] dst=%s %s | bulk=%s | idx=%s | %s".format(
            chunk.segment,
            chunk.index,
            chunk.dstHex,
            chunk.lenSummary,
            chunk.bulkSummary,
            chunk.descIdx,
            chunk.ackSummary,
        )
        emit(
            if (chunk.hadErrorOrWarn) LogLevel.ERROR else LogLevel.TX,
            line,
            chunk.rawDetails.joinToString("\n").ifBlank { null },
        )
    }

    private fun flushPendingWrite32(emit: (LogLevel, String, String?) -> Unit) {
        val pw = pendingWrite32 ?: return
        pendingWrite32 = null
        emit(LogLevel.TX, pw.loSummary, pw.loRaw)
    }

    private fun flushPendingRegVerify(emit: (LogLevel, String, String?) -> Unit) {
        val rv = pendingRegVerify ?: return
        pendingRegVerify = null
        emit(
            LogLevel.INFO,
            "%s%s 0x%04X <= %s".format(
                rv.indexPrefix.orEmpty(),
                rv.displayName,
                rv.baseOffset,
                rv.expectedHex,
            ),
            rv.rawDetails.joinToString("\n").ifBlank { null },
        )
    }

    private fun flushPendingEfuseBlock(emit: (LogLevel, String, String?) -> Unit) {
        val blk = pendingEfuseBlock ?: return
        pendingEfuseBlock = null
        emit(
            LogLevel.RX,
            "[%02d/16] eFuse 0x%s (incomplete words=${blk.readWords})".format(blk.blockIdx, blk.addrHex),
            blk.rawDetails.joinToString("\n").ifBlank { null },
        )
    }

    private fun flushPendingRetry(
        finalOutcome: String?,
        emit: (LogLevel, String, String?) -> Unit,
    ) {
        val pr = pendingRetry ?: return
        pendingRetry = null
        if (pr.count > 1) {
            emit(LogLevel.WARN, pr.lastLine, pr.lastDetail)
        }
        val status = finalOutcome ?: "done"
        emit(LogLevel.INFO, "Retry summary (${pr.key}): ${pr.count} failed attempt(s) -> $status", null)
    }

    companion object {
        private val STEP6_TABLE_HEADER_REGEX =
            Regex("""^\[(\d+)/(\d+)]\s+\(([^)]+)\)\s+(\S+)\s+\(0x([0-9A-Fa-f]+)\)\s+<=\s+(0x[0-9A-Fa-f]+)$""")

        private val WRITE_LO_HI_REGEX =
            Regex("""^WRITE\s+(.+?)\[(lo|hi)]\s+\(addr=0x([0-9A-Fa-f]+),\s*val=(0x[0-9A-Fa-f]+)(?:,\s*[^)]+)?\)\s*->\s*ret=\d+(?:\s*\(([^)]+)\))?$""")

        private val VERIFIED_REG_REGEX =
            Regex("""^VERIFIED\s+(.+?)\s+\(0x([0-9A-Fa-f]+)\)\s+==\s+(0x[0-9A-Fa-f]+)$""")

        private val READ_BACK_DIFF_REGEX =
            Regex("""^READ-BACK DIFF:\s+(.+?)\s+\(0x([0-9A-Fa-f]+)\)\s+wrote=(0x[0-9A-Fa-f]+),\s+read=(0x[0-9A-Fa-f]+)$""")

        private val CONTROL_IN_REGEX =
            Regex("""^controlTransfer IN:\s+(.+?)\s+\(0x([0-9A-Fa-f]+)\)\s+=\s+(0x[0-9A-Fa-f]+)\s+\(ret=\d+\)$""")

        private val POLL_IN_REGEX =
            Regex("""^controlTransfer IN:\s+(\S+)\s+\(poll #(\d+)\)\s+\(0x([0-9A-Fa-f]+)\)\s+=\s+(0x[0-9A-Fa-f]+)\s+\(ret=\d+\)$""")

        private val RETRY_REGEX =
            Regex("""attempt #?(\d+)/(\d+)""")

        private val POLL_NUM_REGEX =
            Regex("""poll #(\d+)""")

        private val EFUSE_BLK_ADDR_REGEX =
            Regex("""blk 0x([0-9A-Fa-f]+)""", RegexOption.IGNORE_CASE)

        private val EFUSE_DATA_REGEX =
            Regex("""MT_EFUSE_DATA(\d)\s+\(blk 0x([0-9A-Fa-f]+)\)""", RegexOption.IGNORE_CASE)

        private val CONTROL_IN_VAL_REGEX =
            Regex("""=\s+(0x[0-9A-Fa-f]+)""")

        private val CHUNK_HEADER_REGEX =
            Regex("""^(ILM|DLM)\s+chunk #(\d+):\s+(len=\d+\s+B)\s+\([^)]+\)\s+->\s+dst=(0x[0-9A-Fa-f]+),\s+TXD=0x[0-9A-Fa-f]+$""")
    }
}
