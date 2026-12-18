package com.example.usb

import android.content.Context
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

data class DongleHistoryEntry(
    val vidPid: String,
    val vendorId: Int,
    val productId: Int,
    val manufacturerName: String?,
    val productName: String?,
    val deviceClassDescription: String,
    val endpointsSummary: String,
    val endpointCount: Int,
    val usbSpeedDescription: String,
    val firstSeenMs: Long,
    val lastSeenMs: Long,
)

object DongleHistoryRepository {

    private const val PREFS_NAME = "dongle_history_store"
    private const val KEY_ENTRIES_JSON = "entries_json_v1"

    private val lock = Any()

    fun loadAll(context: Context): List<DongleHistoryEntry> = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ENTRIES_JSON, null) ?: return emptyList()
        parseJsonArray(raw).sortedByDescending { it.lastSeenMs }
    }

    fun recordConnectedDevices(
        context: Context,
        devices: List<UsbDeviceSummary>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<DongleHistoryEntry> = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existingById = parseJsonArray(prefs.getString(KEY_ENTRIES_JSON, null))
            .associateBy { it.vidPid.uppercase(Locale.US) }
            .toMutableMap()

        for (device in devices) {
            val vidPid = device.vidPidHex().uppercase(Locale.US)
            val prev = existingById[vidPid]
            val endpointsDesc = buildEndpointsSummary(device)
            val sanitizedMfg = sanitizeUsbDescriptorText(device.manufacturerName)
            val sanitizedProd = sanitizeUsbDescriptorText(device.productName)
            val prevMfg = sanitizeUsbDescriptorText(prev?.manufacturerName)
            val prevProd = sanitizeUsbDescriptorText(prev?.productName)
            val updated = DongleHistoryEntry(
                vidPid = vidPid,
                vendorId = device.vendorId,
                productId = device.productId,
                manufacturerName = sanitizedMfg ?: prevMfg,
                productName = sanitizedProd ?: prevProd,
                deviceClassDescription = device.usbClassDescription(),
                endpointsSummary = endpointsDesc,
                endpointCount = device.totalEndpointCount,
                usbSpeedDescription = device.usbSpeedDescription(),
                firstSeenMs = prev?.firstSeenMs ?: nowMs,
                lastSeenMs = maxOf(nowMs, prev?.lastSeenMs ?: nowMs),
            )
            existingById[vidPid] = updated
        }

        val sorted = existingById.values.sortedByDescending { it.lastSeenMs }
        prefs.edit().putString(KEY_ENTRIES_JSON, encodeJsonArray(sorted)).apply()
        sorted
    }

    fun deleteEntry(context: Context, vidPid: String): List<DongleHistoryEntry> = synchronized(lock) {
        val normalized = vidPid.trim().uppercase(Locale.US)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val remaining = parseJsonArray(prefs.getString(KEY_ENTRIES_JSON, null))
            .filterNot { it.vidPid.uppercase(Locale.US) == normalized }
            .sortedByDescending { it.lastSeenMs }
        prefs.edit().putString(KEY_ENTRIES_JSON, encodeJsonArray(remaining)).apply()
        remaining
    }

    fun clearAll(context: Context): List<DongleHistoryEntry> = synchronized(lock) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().remove(KEY_ENTRIES_JSON).apply()
        emptyList()
    }

    private fun buildEndpointsSummary(device: UsbDeviceSummary): String {
        val epList = device.interfaces.flatMap { intf ->
            intf.endpoints.map { ep ->
                "${ep.typeLabel()} ${ep.directionLabel()} ${ep.addressHex()} (${ep.maxPacketSize}B)"
            }
        }
        return if (epList.isEmpty()) {
            "${device.totalEndpointCount} endpoint(s) across ${device.interfaces.size} interface(s)"
        } else {
            "${device.totalEndpointCount} endpoint(s) across ${device.interfaces.size} if: ${epList.joinToString(", ")}"
        }
    }

    private fun parseJsonArray(raw: String?): List<DongleHistoryEntry> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val vidPid = obj.optString("vidPid").trim().uppercase(Locale.US)
                    if (vidPid.isEmpty()) continue
                    add(
                        DongleHistoryEntry(
                            vidPid = vidPid,
                            vendorId = obj.optInt("vendorId", 0),
                            productId = obj.optInt("productId", 0),
                            manufacturerName = sanitizeUsbDescriptorText(obj.optString("manufacturerName")),
                            productName = sanitizeUsbDescriptorText(obj.optString("productName")),
                            deviceClassDescription = obj.optString("deviceClassDescription", "Unknown"),
                            endpointsSummary = obj.optString("endpointsSummary", "0 endpoint(s)"),
                            endpointCount = obj.optInt("endpointCount", 0),
                            usbSpeedDescription = obj.optString("usbSpeedDescription", "Unknown USB speed"),
                            firstSeenMs = obj.optLong("firstSeenMs", 0L),
                            lastSeenMs = obj.optLong("lastSeenMs", 0L),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun encodeJsonArray(entries: List<DongleHistoryEntry>): String {
        val array = JSONArray()
        for (entry in entries) {
            val obj = JSONObject().apply {
                put("vidPid", entry.vidPid)
                put("vendorId", entry.vendorId)
                put("productId", entry.productId)
                put("manufacturerName", entry.manufacturerName.orEmpty())
                put("productName", entry.productName.orEmpty())
                put("deviceClassDescription", entry.deviceClassDescription)
                put("endpointsSummary", entry.endpointsSummary)
                put("endpointCount", entry.endpointCount)
                put("usbSpeedDescription", entry.usbSpeedDescription)
                put("firstSeenMs", entry.firstSeenMs)
                put("lastSeenMs", entry.lastSeenMs)
            }
            array.put(obj)
        }
        return array.toString()
    }
}
