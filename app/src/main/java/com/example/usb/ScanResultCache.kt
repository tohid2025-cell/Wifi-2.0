package com.example.usb

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lightweight cache of the last scanned 2.4 GHz Wi-Fi networks so the Home list
 * is not empty after an app restart. Never stores Wi-Fi passwords.
 */
object ScanResultCache {
    private const val PREFS_NAME = "usb_switcher_scan_cache"
    private const val KEY_NETWORKS_JSON = "last_scanned_networks_json"
    private const val KEY_SAVED_AT_MS = "last_scanned_at_ms"

    data class CachedScanSnapshot(
        val networks: List<ScannedWifiNetwork>,
        val savedAtMs: Long,
    )

    fun serialize(networks: List<ScannedWifiNetwork>): String {
        val arr = JSONArray()
        networks.forEach { net ->
            val obj = JSONObject()
                .put("ssid", net.ssid)
                .put("bssid", net.bssid)
                .put("channel", net.channel)
                .put("rssiDbm", net.rssiDbm)
                .put("isSecured", net.isSecured)
                .put("hasSavedPassword", net.hasSavedPassword)
                .put("wpsEnabled", net.wpsEnabled)
            arr.put(obj)
        }
        return arr.toString()
    }

    fun deserialize(rawJson: String?, savedSsids: Set<String> = emptySet()): List<ScannedWifiNetwork> {
        if (rawJson.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(rawJson)
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val ssid = obj.optString("ssid").trim()
                    val bssid = obj.optString("bssid").trim()
                    if (ssid.isBlank() && bssid.isBlank()) continue
                    val savedFlag = obj.optBoolean("hasSavedPassword", false) || savedSsids.contains(ssid)
                    add(
                        ScannedWifiNetwork(
                            ssid = ssid,
                            bssid = bssid,
                            channel = obj.optInt("channel", 1),
                            rssiDbm = obj.optInt("rssiDbm", -70),
                            isSecured = obj.optBoolean("isSecured", true),
                            hasSavedPassword = savedFlag,
                            wpsEnabled = obj.optBoolean("wpsEnabled", false),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    fun save(context: Context, networks: List<ScannedWifiNetwork>) {
        if (networks.isEmpty()) return
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_NETWORKS_JSON, serialize(networks))
            .putLong(KEY_SAVED_AT_MS, System.currentTimeMillis())
            .apply()
    }

    fun load(context: Context, savedSsids: Set<String> = emptySet()): CachedScanSnapshot {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_NETWORKS_JSON, null)
        val ts = prefs.getLong(KEY_SAVED_AT_MS, 0L)
        return CachedScanSnapshot(
            networks = deserialize(raw, savedSsids),
            savedAtMs = ts,
        )
    }
}
