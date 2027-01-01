package com.example.usb

/**
 * Pure helper that merges Step 12 Passive Scan and Step 13 Active Scan networks
 * into a deduplicated, RSSI-sorted list for the Wi-Fi selector UI.
 */
object WifiNetworkListMerger {

    fun merge(
        passiveResult: Mt7601uPassiveScanResult?,
        activeResult: Mt7601uActiveScanResult?,
        savedSsids: Set<String> = emptySet(),
    ): List<ScannedWifiNetwork> {
        data class MutableAp(
            var ssid: String,
            val bssid: String,
            var channel: Int,
            var rssiDbm: Int,
            var isSecured: Boolean,
            var wpsEnabled: Boolean,
        )

        val byBssid = LinkedHashMap<String, MutableAp>()

        fun absorb(
            ssid: String,
            bssid: String,
            channel: Int,
            rssiDbm: Int,
            isSecured: Boolean,
            wpsEnabled: Boolean,
        ) {
            val cleanSsid = ssid.trim().ifEmpty { "<hidden>" }
            val existing = byBssid[bssid]
            if (existing == null) {
                byBssid[bssid] = MutableAp(
                    ssid = cleanSsid,
                    bssid = bssid,
                    channel = channel,
                    rssiDbm = rssiDbm,
                    isSecured = isSecured,
                    wpsEnabled = wpsEnabled,
                )
            } else {
                if (existing.ssid == "<hidden>" && cleanSsid != "<hidden>") {
                    existing.ssid = cleanSsid
                }
                if (rssiDbm >= existing.rssiDbm) {
                    existing.rssiDbm = rssiDbm
                    existing.channel = channel
                }
                existing.isSecured = existing.isSecured || isSecured
                existing.wpsEnabled = existing.wpsEnabled || wpsEnabled
            }
        }

        passiveResult?.networks?.forEach { net ->
            absorb(net.ssid, net.bssid, net.channel, net.rssiDbm, net.isSecured, net.wpsEnabled)
        }
        activeResult?.responders?.forEach { resp ->
            absorb(resp.ssid, resp.bssid, resp.channel, resp.rssiDbm, resp.isSecured, resp.wpsEnabled)
        }

        // Group named SSIDs across multiple BSSIDs by strongest signal so list stays tidy
        val byKey = LinkedHashMap<String, ScannedWifiNetwork>()
        for (ap in byBssid.values) {
            val isHidden = ap.ssid == "<hidden>"
            val key = if (isHidden) "hidden:${ap.bssid}" else "ssid:${ap.ssid}"
            val hasSaved = !isHidden && savedSsids.contains(ap.ssid)
            val candidate = ScannedWifiNetwork(
                ssid = ap.ssid,
                bssid = ap.bssid,
                channel = ap.channel,
                rssiDbm = ap.rssiDbm,
                isSecured = ap.isSecured,
                hasSavedPassword = hasSaved,
                wpsEnabled = ap.wpsEnabled,
            )
            val prev = byKey[key]
            if (prev == null) {
                byKey[key] = candidate
            } else {
                byKey[key] = ScannedWifiNetwork(
                    ssid = prev.ssid,
                    bssid = if (candidate.rssiDbm >= prev.rssiDbm) candidate.bssid else prev.bssid,
                    channel = if (candidate.rssiDbm >= prev.rssiDbm) candidate.channel else prev.channel,
                    rssiDbm = maxOf(prev.rssiDbm, candidate.rssiDbm),
                    isSecured = prev.isSecured || candidate.isSecured,
                    hasSavedPassword = prev.hasSavedPassword || candidate.hasSavedPassword,
                    wpsEnabled = prev.wpsEnabled || candidate.wpsEnabled,
                )
            }
        }

        return byKey.values.sortedWith(
            compareBy<ScannedWifiNetwork> { it.ssid == "<hidden>" }
                .thenByDescending { it.rssiDbm }
                .thenBy { it.ssid.lowercase() },
        )
    }
}
