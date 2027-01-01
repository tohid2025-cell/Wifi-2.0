package com.example.usb

import java.util.Locale

enum class ErrorCategory {
    GENERIC,
    USB,
    WIFI,
    VPN,
    NETWORK,
    UPDATE_CHECK,
    APK_INSTALL,
}

object PlainErrorFormatter {

    const val APK_INSTALL_BLOCKED_FALLBACK_MESSAGE =
        "Android blocked the in-app install. Opening the system installer. On Xiaomi/MIUI also check Settings > Apps > USB Switcher > Other permissions (install apps)."

    fun toPlainMessage(rawError: String?): String = toPlainMessage(rawError, ErrorCategory.GENERIC)

    fun toPlainMessage(rawError: String?, category: ErrorCategory): String {
        val raw = rawError?.trim().orEmpty()
        if (raw.isEmpty()) return defaultMessageFor(category)
        val lower = raw.lowercase(Locale.US)

        return when (category) {
            ErrorCategory.APK_INSTALL -> formatApkInstallError(raw, lower)
            ErrorCategory.UPDATE_CHECK -> formatUpdateCheckError(raw, lower)
            ErrorCategory.NETWORK -> formatNetworkError(raw, lower)
            ErrorCategory.USB -> formatUsbError(raw, lower)
            ErrorCategory.WIFI -> formatWifiError(raw, lower)
            ErrorCategory.VPN -> formatVpnError(raw, lower)
            ErrorCategory.GENERIC -> formatGenericError(raw, lower)
        }
    }

    private fun defaultMessageFor(category: ErrorCategory): String = when (category) {
        ErrorCategory.APK_INSTALL -> "Could not install the update. Try opening the system installer or downloading from the release page."
        ErrorCategory.UPDATE_CHECK -> "Could not check for updates right now. Please try again shortly."
        ErrorCategory.NETWORK -> "No internet connection. Check your connection and try again."
        ErrorCategory.USB -> "Could not talk to the USB dongle. Check the cable and OTG connection, then try again."
        ErrorCategory.WIFI -> "Could not connect to Wi-Fi. Check the password and try again."
        ErrorCategory.VPN -> "VPN connection stopped. Try starting it again."
        ErrorCategory.GENERIC -> "Something went wrong. Check Diagnostics for details."
    }

    private fun formatApkInstallError(raw: String, lower: String): String = when {
        lower.contains("could not verify the signature") ||
            lower.contains("could not read the update signing certificate") ->
            "Could not verify the signature, Android will verify it during install"

        lower.contains("android blocked the in-app install") ->
            APK_INSTALL_BLOCKED_FALLBACK_MESSAGE

        lower.contains("different key") ||
            lower.contains("status_failure_conflict") ||
            lower.contains("update_incompatible") ||
            lower.contains("signatures do not match") ||
            lower.contains("signing") ->
            "This update uses a different signing key. Uninstall the app once, then install the new version."

        lower.contains("status_failure_storage") ||
            lower.contains("insufficient storage") ||
            lower.contains("no space") ->
            "Not enough free storage space. Free some space and try again."

        lower.contains("download incomplete") ||
            lower.contains("not a valid apk") ||
            lower.contains("missing androidmanifest") ||
            lower.contains("html instead of apk") ||
            lower.contains("sha-256 mismatch") ->
            "Update file is incomplete, try downloading again."

        lower.contains("unknown app") ||
            lower.contains("allow from this source") ||
            lower.contains("install_packages") ||
            lower.contains("enable 'install unknown apps'") ->
            "Allow installing unknown apps for USB Switcher, then tap Install again."

        lower.contains("status_failure_aborted") ||
            lower.contains("cancelled") ||
            lower.contains("canceled") ->
            "Install was canceled. Tap Install to try again."

        lower.contains("status_failure_incompatible") ||
            lower.contains("incompatible") ||
            lower.contains("abi") ->
            "This update APK is not compatible with this phone."

        lower.contains("status_failure_invalid") ||
            lower.contains("parse") ||
            lower.contains("corrupt") ->
            "Update file looks invalid or incomplete. Download it again."

        lower.contains("permission denied") ||
            lower.contains("internal_error") ||
            lower.contains("status_failure_blocked") ||
            lower.contains("install_failed") ||
            lower.contains("status_failure") ||
            lower.contains("packageinstaller") ||
            lower.contains("miui") ||
            lower.contains("hyperos") ->
            APK_INSTALL_BLOCKED_FALLBACK_MESSAGE

        looksPlain(raw) -> raw
        else -> "Could not install the update. Try opening the system installer or the release page."
    }

    private fun formatUpdateCheckError(raw: String, lower: String): String = when {
        lower.contains("too many checks. will check again") -> raw

        lower.contains("rate limit") ||
            lower.contains("http 429") ||
            lower.contains("429") ||
            lower.contains("http 403") ->
            "GitHub temporarily limited update checks. Please wait a little while and try again."

        lower.contains("coming soon") ||
            lower.contains("asset not ready") ->
            "Update is still uploading. Please wait for the countdown."

        lower.contains("no internet") ||
            lower.contains("offline") ||
            lower.contains("unknownhost") ||
            lower.contains("network is unreachable") ||
            lower.contains("connectexception") ||
            lower.contains("failed to connect") ||
            lower.contains("dns lookup") ->
            "No internet connection. Check your connection and try again."

        lower.contains("timeout") || lower.contains("timed out") ->
            "Update check took too long and timed out. Try again shortly."

        lower.contains("permission denied") ->
            "GitHub denied the update check request. Please try again later."

        looksPlain(raw) -> raw
        else -> "Could not check for updates right now. Please try again shortly."
    }

    private fun formatNetworkError(raw: String, lower: String): String = when {
        lower.contains("too many checks. will check again") -> raw

        lower.contains("rate limit") ||
            lower.contains("http 429") ||
            lower.contains("429") ||
            lower.contains("http 403") ->
            "The server temporarily limited requests. Please wait a moment and try again."

        lower.contains("no internet") ||
            lower.contains("offline") ||
            lower.contains("unknownhost") ||
            lower.contains("network is unreachable") ||
            lower.contains("connectexception") ||
            lower.contains("failed to connect") ||
            lower.contains("dns lookup") ->
            "No internet connection. Check your connection and try again."

        lower.contains("timeout") || lower.contains("timed out") ->
            "The connection took too long and timed out. Try again."

        lower.contains("blocklist") && (lower.contains("download") || lower.contains("failed") || lower.contains("http")) ->
            "Blocklist could not be downloaded, using the saved copy."

        looksPlain(raw) -> raw
        else -> "Network error occurred. Check Diagnostics for technical details."
    }

    private fun formatUsbError(raw: String, lower: String): String = when {
        lower.contains("enodev") ||
            lower.contains("usb detached") ||
            lower.contains("device detached") ||
            lower.contains("unplugged") ||
            (lower.contains("removed") && lower.contains("usb")) ->
            "USB disconnected. Check the cable and the OTG connection."

        lower.contains("permission denied") ||
            lower.contains("usb permission") ->
            "USB access was denied. Replug the dongle and tap OK when Android asks for permission."

        lower.contains("firmware not running") ||
            lower.contains("firmware not cached") ||
            lower.contains("com_reg0") ->
            "The dongle is not ready yet. Unplug it for 3 seconds, plug it back in, and retry."

        lower.contains("controltransfer") ||
            lower.contains("bulktransfer") ||
            lower.contains("ret=-1") ||
            lower.contains("returned -1") ||
            lower.contains("claiminterface") ||
            lower.contains("claim interface") ||
            lower.contains("opendevice") ||
            lower.contains("ioexception") ->
            "Could not talk to the USB dongle. Check the cable and OTG connection, then try again."

        lower.contains("stuck at ") -> raw

        looksPlain(raw) -> raw
        else -> "Could not talk to the USB dongle. Check the cable and OTG connection, then try again."
    }

    private fun formatWifiError(raw: String, lower: String): String = when {
        lower.contains("enodev") ||
            lower.contains("usb detached") ||
            lower.contains("device detached") ||
            lower.contains("unplugged") ->
            "USB disconnected. Check the cable and the OTG connection."

        lower.contains("usb permission") ->
            "USB access was denied. Replug the dongle and tap OK when Android asks for permission."

        lower.contains("mic fail") ||
            lower.contains("mic error") ||
            lower.contains("wrong password") ||
            lower.contains("wrong passphrase") ||
            lower.contains("psk") ->
            "Wi-Fi password looks wrong. Check the password and try again."

        lower.contains("dhcp") ->
            "Could not get an IP address from the router. Try connecting again."

        lower.contains("ap not found") ||
            lower.contains("network not found") ->
            "Could not find that 2.4 GHz Wi-Fi network. Move closer to the router and scan again."

        lower.contains("timeout") || lower.contains("timed out") ->
            "The connection took too long and timed out. Move closer to the router or try again."

        lower.contains("another vpn") ||
            lower.contains("vpn was revoked") ||
            lower.contains("vpn establish failed") ->
            "Another VPN is active, stop it first."

        lower.contains("vpn permission denied") ->
            "VPN access was denied. Tap Connect and allow the VPN prompt."

        lower.contains("controltransfer") ||
            lower.contains("bulktransfer") ||
            lower.contains("ret=-1") ||
            lower.contains("returned -1") ||
            lower.contains("claiminterface") ||
            lower.contains("opendevice") ||
            lower.contains("ioexception") ->
            "Could not talk to the USB dongle. Check the cable and OTG connection, then try again."

        looksPlain(raw) -> raw
        else -> "Connection error occurred. Open Diagnostics for technical details."
    }

    private fun formatVpnError(raw: String, lower: String): String = when {
        lower.contains("no internet network found") ->
            StandaloneVpnController.NO_INTERNET_MESSAGE

        lower.contains("another vpn") ||
            lower.contains("vpn was revoked") ||
            lower.contains("vpn establish failed") ->
            "Another VPN is active, stop it first."

        lower.contains("permission denied") ->
            "VPN permission was denied. Tap Start and allow the VPN prompt."

        looksPlain(raw) -> raw
        else -> "VPN connection stopped. Check Diagnostics for details."
    }

    private fun formatGenericError(raw: String, lower: String): String = when {
        lower.contains("install_failed") ||
            lower.contains("packageinstaller") ||
            lower.contains("status_failure_conflict") ||
            lower.contains("status_failure_storage") ||
            lower.contains("status_failure_blocked") ||
            lower.contains("status_failure_invalid") ||
            lower.contains("status_failure_incompatible") ||
            lower.contains("status_failure_aborted") ||
            lower.contains("status_failure") ||
            lower.contains("could not verify the signature") ||
            lower.contains("could not read the update signing certificate") ||
            lower.contains("android blocked the in-app install") ||
            lower.contains("download incomplete") ||
            lower.contains("not a valid apk") ||
            lower.contains("missing androidmanifest") ||
            lower.contains("html instead of apk") ||
            lower.contains("sha-256 mismatch") ||
            lower.contains("unknown app") ||
            lower.contains("allow from this source") ||
            lower.contains("install_packages") ->
            formatApkInstallError(raw, lower)

        lower.contains("enodev") ||
            lower.contains("usb detached") ||
            lower.contains("device detached") ||
            lower.contains("unplugged") ||
            (lower.contains("removed") && lower.contains("usb")) ->
            "USB disconnected. Check the cable and the OTG connection."

        lower.contains("another vpn") ||
            lower.contains("vpn was revoked") ||
            lower.contains("vpn establish failed") ->
            "Another VPN is active, stop it first."

        lower.contains("blocklist") && (lower.contains("download") || lower.contains("failed") || lower.contains("http")) ->
            "Blocklist could not be downloaded, using the saved copy."

        lower.contains("usb permission") ||
            lower.contains("permission denied") ->
            "USB access was denied. Replug the dongle and tap OK when Android asks for permission."

        lower.contains("controltransfer") ||
            lower.contains("bulktransfer") ||
            lower.contains("ret=-1") ||
            lower.contains("returned -1") ||
            lower.contains("claiminterface") ||
            lower.contains("claim interface") ||
            lower.contains("opendevice") ||
            lower.contains("ioexception") ->
            "Could not talk to the USB dongle. Check the cable and OTG connection, then try again."

        lower.contains("mic fail") ||
            lower.contains("mic error") ||
            lower.contains("wrong password") ||
            lower.contains("wrong passphrase") ||
            lower.contains("psk") ->
            "Wi-Fi password looks wrong. Check the password and try again."

        lower.contains("too many checks. will check again") -> raw

        lower.contains("rate limit") ||
            lower.contains("http 429") ||
            lower.contains("429") ||
            lower.contains("http 403") ->
            "GitHub temporarily limited update checks. Please wait a little while and try again."

        lower.contains("no internet") ||
            lower.contains("offline") ||
            lower.contains("unknownhost") ||
            lower.contains("network is unreachable") ||
            lower.contains("connectexception") ||
            lower.contains("failed to connect") ||
            lower.contains("dns lookup") ->
            "No internet connection. Check your connection and try again."

        lower.contains("dhcp") ->
            "Could not get an IP address from the router. Try connecting again."

        lower.contains("coming soon") ||
            lower.contains("asset not ready") ->
            "Update is still uploading. Please wait for the countdown."

        lower.contains("stuck at ") -> raw

        lower.contains("low_memory") ||
            lower.contains("out of memory") ||
            lower.contains("lmk") ->
            "App closed because the system ran out of memory."

        lower.contains("reason_anr") ||
            lower.contains("stopped responding") ->
            "App closed because it stopped responding."

        lower.contains("crash_native") ||
            lower.contains("low-level crash") ->
            "App closed due to a low-level system error."

        lower.contains("timeout") || lower.contains("timed out") ->
            "The connection took too long and timed out. Move closer to the router or try again."

        lower.contains("firmware not running") ||
            lower.contains("firmware not cached") ||
            lower.contains("com_reg0") ->
            "The dongle is not ready yet. Unplug it for 3 seconds, plug it back in, and retry."

        lower.contains("ap not found") ||
            lower.contains("network not found") ->
            "Could not find that 2.4 GHz Wi-Fi network. Move closer to the router and scan again."

        looksPlain(raw) -> raw
        else -> "Connection error occurred. Open Diagnostics for technical details."
    }

    private fun looksPlain(raw: String): Boolean =
        !raw.contains("Exception") &&
            !raw.contains("0x") &&
            !raw.contains("ret=") &&
            !raw.contains("HTTP ") &&
            !raw.contains("STATUS_") &&
            !raw.contains("INSTALL_FAILED") &&
            raw.length <= 110
}
