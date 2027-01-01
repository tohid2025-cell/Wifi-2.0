package com.example.usb

/**
 * Result of parsing a standard Wi-Fi QR code (`WIFI:T:...;S:...;P:...;H:...;;`).
 * [toString] always redacts [password] so credentials can never leak into logs or summaries.
 */
data class ParsedWifiQr(
    val ssid: String,
    val password: String,
    val authType: WifiQrAuthType,
    val hidden: Boolean,
) {
    val isSecured: Boolean
        get() = authType != WifiQrAuthType.OPEN && password.isNotEmpty()

    override fun toString(): String =
        "ParsedWifiQr(ssid=$ssid, password=[REDACTED], authType=$authType, hidden=$hidden)"
}

enum class WifiQrAuthType {
    WPA,
    WEP,
    OPEN,
}

sealed interface WifiQrParseResult {
    data class Valid(val network: ParsedWifiQr) : WifiQrParseResult
    data class Invalid(val reason: String) : WifiQrParseResult
}

object WifiQrParser {

    fun parse(rawPayload: String?): WifiQrParseResult {
        val trimmed = rawPayload?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return WifiQrParseResult.Invalid("QR code is empty. Enter the Wi-Fi details manually.")
        }
        if (!trimmed.startsWith("WIFI:", ignoreCase = true)) {
            return WifiQrParseResult.Invalid("Not a Wi-Fi QR code. Scan the router Wi-Fi QR or enter details manually.")
        }

        val body = trimmed.substring(5)
        val fields = splitEscapedFields(body)
        if (fields.isEmpty()) {
            return WifiQrParseResult.Invalid("Wi-Fi QR code is missing network details.")
        }

        var rawType: String? = null
        var rawSsid: String? = null
        var rawPassword: String? = null
        var rawHidden: String? = null

        for (field in fields) {
            if (field.isEmpty()) continue
            val colonIdx = findUnescapedColon(field)
            if (colonIdx <= 0) continue
            val key = field.substring(0, colonIdx).trim().uppercase()
            val valueRaw = field.substring(colonIdx + 1)
            val unquoted = unquoteIfWrapped(valueRaw)
            val value = unescape(unquoted)
            when (key) {
                "T" -> rawType = value.trim()
                "S" -> rawSsid = value
                "P" -> rawPassword = value
                "H" -> rawHidden = value.trim()
            }
        }

        val ssid = rawSsid.orEmpty()
        if (ssid.isBlank()) {
            return WifiQrParseResult.Invalid("Wi-Fi QR code does not contain a network name (SSID).")
        }

        val authType = when (rawType?.uppercase()) {
            null, "", "NOPASS", "NONE", "OPEN" -> WifiQrAuthType.OPEN
            "WEP" -> WifiQrAuthType.WEP
            "WPA", "WPA2", "WPA3", "WPA/WPA2", "WPA2/WPA3", "SAE" -> WifiQrAuthType.WPA
            else -> return WifiQrParseResult.Invalid("Unsupported Wi-Fi security type in QR code ($rawType).")
        }

        val password = if (authType == WifiQrAuthType.OPEN) "" else rawPassword.orEmpty()
        if (authType != WifiQrAuthType.OPEN && password.isEmpty()) {
            return WifiQrParseResult.Invalid("Wi-Fi QR code is missing the password for this secured network.")
        }

        val hidden = rawHidden.equals("true", ignoreCase = true)

        return WifiQrParseResult.Valid(
            ParsedWifiQr(
                ssid = ssid,
                password = password,
                authType = authType,
                hidden = hidden,
            ),
        )
    }

    private fun splitEscapedFields(body: String): List<String> {
        val result = ArrayList<String>()
        val current = StringBuilder()
        var escaped = false
        var inQuotes = false
        for (ch in body) {
            if (escaped) {
                current.append('\\').append(ch)
                escaped = false
                continue
            }
            when (ch) {
                '\\' -> escaped = true
                '"' -> {
                    inQuotes = !inQuotes
                    current.append(ch)
                }
                ';' -> {
                    if (inQuotes) {
                        current.append(ch)
                    } else {
                        result.add(current.toString())
                        current.setLength(0)
                    }
                }
                else -> current.append(ch)
            }
        }
        if (escaped) current.append('\\')
        if (current.isNotEmpty()) result.add(current.toString())
        return result
    }

    private fun findUnescapedColon(field: String): Int {
        var escaped = false
        for (i in field.indices) {
            val ch = field[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\') {
                escaped = true
            } else if (ch == ':') {
                return i
            }
        }
        return -1
    }

    private fun unquoteIfWrapped(raw: String): String {
        if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) {
            return raw.substring(1, raw.length - 1)
        }
        return raw
    }

    private fun unescape(value: String): String {
        val out = StringBuilder(value.length)
        var i = 0
        while (i < value.length) {
            val ch = value[i]
            if (ch == '\\' && i + 1 < value.length) {
                val next = value[i + 1]
                when (next) {
                    ';', ',', ':', '\\', '"' -> {
                        out.append(next)
                        i += 2
                        continue
                    }
                }
            }
            out.append(ch)
            i += 1
        }
        return out.toString()
    }
}
