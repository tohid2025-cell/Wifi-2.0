package com.example.usb

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import java.net.Inet4Address

enum class DnsUpstreamChoice(
    val id: String,
    val label: String,
    val description: String,
    val defaultIp: String?,
) {
    SYSTEM(
        id = "system",
        label = "System default",
        description = "Uses the network's current DNS resolver.",
        defaultIp = null,
    ),
    CLOUDFLARE_MALWARE(
        id = "cloudflare_malware",
        label = "Cloudflare 1.1.1.2 (Malware)",
        description = "Blocks known malware domains at the resolver.",
        defaultIp = "1.1.1.2",
    ),
    QUAD9(
        id = "quad9",
        label = "Quad9 9.9.9.9",
        description = "Threat-blocking DNS resolver.",
        defaultIp = "9.9.9.9",
    ),
    CUSTOM(
        id = "custom",
        label = "Custom IPv4 DNS",
        description = "Enter your own IPv4 DNS server.",
        defaultIp = null,
    );

    companion object {
        val ALL_CHOICES: List<DnsUpstreamChoice> = entries

        fun fromId(id: String?): DnsUpstreamChoice =
            entries.firstOrNull { it.id == id } ?: CLOUDFLARE_MALWARE
    }
}

object DnsUpstreamPrefs {
    private const val PREFS_NAME = "dns_upstream_prefs"
    private const val KEY_STANDALONE_CHOICE = "standalone_dns_choice"
    private const val KEY_STANDALONE_CUSTOM_IP = "standalone_custom_dns_ip"
    private const val KEY_DONGLE_CHOICE = "dongle_dns_choice"
    private const val KEY_DONGLE_CUSTOM_IP = "dongle_custom_dns_ip"

    fun getStandaloneChoice(context: Context): DnsUpstreamChoice =
        DnsUpstreamChoice.fromId(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_STANDALONE_CHOICE, DnsUpstreamChoice.CLOUDFLARE_MALWARE.id),
        )

    fun setStandaloneChoice(context: Context, choice: DnsUpstreamChoice) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STANDALONE_CHOICE, choice.id)
            .apply()
    }

    fun getStandaloneCustomIp(context: Context): String =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_STANDALONE_CUSTOM_IP, "")
            .orEmpty()

    fun setStandaloneCustomIp(context: Context, ip: String) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_STANDALONE_CUSTOM_IP, ip.trim())
            .apply()
    }

    fun getDongleChoice(context: Context): DnsUpstreamChoice =
        DnsUpstreamChoice.fromId(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_DONGLE_CHOICE, DnsUpstreamChoice.SYSTEM.id),
        )

    fun setDongleChoice(context: Context, choice: DnsUpstreamChoice) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DONGLE_CHOICE, choice.id)
            .apply()
    }

    fun getDongleCustomIp(context: Context): String =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_DONGLE_CUSTOM_IP, "")
            .orEmpty()

    fun setDongleCustomIp(context: Context, ip: String) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DONGLE_CUSTOM_IP, ip.trim())
            .apply()
    }

    fun resolveStandaloneUpstreamIp(context: Context): String {
        val choice = getStandaloneChoice(context)
        return when (choice) {
            DnsUpstreamChoice.CLOUDFLARE_MALWARE -> "1.1.1.2"
            DnsUpstreamChoice.QUAD9 -> "9.9.9.9"
            DnsUpstreamChoice.CUSTOM -> {
                val custom = getStandaloneCustomIp(context)
                if (isValidIpv4(custom)) custom else "1.1.1.2"
            }
            DnsUpstreamChoice.SYSTEM -> findSystemIpv4Dns(context) ?: "1.1.1.2"
        }
    }

    fun resolveDongleDnsServers(context: Context, defaultServers: List<String>): List<String> {
        val choice = getDongleChoice(context)
        return when (choice) {
            DnsUpstreamChoice.SYSTEM -> defaultServers
            DnsUpstreamChoice.CLOUDFLARE_MALWARE -> listOf("1.1.1.2", "1.0.0.2") + defaultServers
            DnsUpstreamChoice.QUAD9 -> listOf("9.9.9.9", "149.112.112.112") + defaultServers
            DnsUpstreamChoice.CUSTOM -> {
                val custom = getDongleCustomIp(context)
                if (isValidIpv4(custom)) listOf(custom) + defaultServers else defaultServers
            }
        }.distinct()
    }

    fun isValidIpv4(raw: String): Boolean =
        Mt7601uWpa2CompleteFrames.parseIpv4Address(raw.trim()) != null

    private fun findSystemIpv4Dns(context: Context): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val net = cm.activeNetwork ?: return null
        val lp: LinkProperties = cm.getLinkProperties(net) ?: return null
        return lp.dnsServers
            .firstOrNull { it is Inet4Address && it.hostAddress != null }
            ?.hostAddress
    }
}
