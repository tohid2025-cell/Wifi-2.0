package com.example.usb

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

enum class DomainFilterReason {
    ALLOWED_DEFAULT,
    USER_ALLOW_LIST,
    USER_BLOCK_LIST,
    BLOCKLIST,
    FILTER_DISABLED,
}

data class DomainCheckResult(
    val domain: String,
    val blocked: Boolean,
    val reason: DomainFilterReason,
    val matchedRule: String? = null,
)

data class RecentBlockedDomain(
    val domain: String,
    val timestampMs: Long,
    val source: String,
)

data class DomainFilterSnapshot(
    val enabled: Boolean = false,
    val blocklistDomainCount: Int = 0,
    val userAllowCount: Int = 0,
    val userBlockCount: Int = 0,
    val blockedToday: Long = 0L,
    val blockedTotal: Long = 0L,
    val recentBlocked: List<RecentBlockedDomain> = emptyList(),
    val userAllowList: List<String> = emptyList(),
    val userBlockList: List<String> = emptyList(),
)

/**
 * Memory-bounded, case-insensitive domain filter supporting exact and parent-domain (subdomain)
 * matching. Evaluation order:
 * 1. If disabled -> allow (FILTER_DISABLED)
 * 2. User Allow list (always wins — exact or parent domain)
 * 3. User Block list (exact or parent domain)
 * 4. Downloaded blocklists (exact or parent domain)
 * 5. Otherwise -> allow (ALLOWED_DEFAULT)
 */
object DomainFilter {

    const val MAX_BLOCKLIST_DOMAINS = 250_000
    private const val MAX_RECENT_BLOCKED = 80
    private const val PREFS_NAME = "domain_filter_prefs"
    private const val KEY_ENABLED = "filter_enabled"
    private const val KEY_USER_ALLOW = "user_allow_domains"
    private const val KEY_USER_BLOCK = "user_block_domains"
    private const val KEY_BLOCKED_TOTAL = "blocked_total"
    private const val KEY_BLOCKED_TODAY = "blocked_today"
    private const val KEY_BLOCKED_DAY_STAMP = "blocked_day_stamp"

    const val HONEST_LIMITATION_NOTICE =
        "Not 100% protection: brand-new bad sites may not be listed and some good sites may be blocked. Apps that use their own encrypted DNS can bypass this."

    private val lock = Any()

    @Volatile
    private var enabled: Boolean = false

    @Volatile
    private var blocklistDomains: HashSet<String> = HashSet()

    private val blocklistGeneration = AtomicLong(0L)

    @Volatile
    private var userAllowDomains: LinkedHashSet<String> = LinkedHashSet()

    @Volatile
    private var userBlockDomains: LinkedHashSet<String> = LinkedHashSet()

    private val blockedTodayCounter = AtomicLong(0L)
    private val blockedTotalCounter = AtomicLong(0L)

    @Volatile
    private var currentDayStamp: String = todayStamp()

    private val recentBlockedList = CopyOnWriteArrayList<RecentBlockedDomain>()

    private val _snapshot = MutableStateFlow(DomainFilterSnapshot())
    val snapshot: StateFlow<DomainFilterSnapshot> = _snapshot.asStateFlow()

    @Volatile
    private var prefsContext: Context? = null

    fun initFromPrefs(context: Context) {
        val appCtx = context.applicationContext
        prefsContext = appCtx
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedDay = prefs.getString(KEY_BLOCKED_DAY_STAMP, null)
        val today = todayStamp()
        val loadedToday = if (savedDay == today) prefs.getLong(KEY_BLOCKED_TODAY, 0L) else 0L
        val loadedTotal = prefs.getLong(KEY_BLOCKED_TOTAL, 0L)
        synchronized(lock) {
            enabled = prefs.getBoolean(KEY_ENABLED, false)
            currentDayStamp = today
            blockedTodayCounter.set(loadedToday)
            blockedTotalCounter.set(loadedTotal)
            userAllowDomains = LinkedHashSet(
                prefs.getStringSet(KEY_USER_ALLOW, emptySet()).orEmpty()
                    .mapNotNull { normalizeDomain(it) },
            )
            userBlockDomains = LinkedHashSet(
                prefs.getStringSet(KEY_USER_BLOCK, emptySet()).orEmpty()
                    .mapNotNull { normalizeDomain(it) },
            )
        }
        publishSnapshot()
    }

    fun isEnabled(): Boolean = enabled

    fun setEnabled(newEnabled: Boolean, context: Context? = prefsContext) {
        enabled = newEnabled
        context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.putBoolean(KEY_ENABLED, newEnabled)
            ?.apply()
        publishSnapshot()
    }

    fun getBlocklistGeneration(): Long = blocklistGeneration.get()

    fun replaceBlocklistDomains(domains: Collection<String>, maxSize: Int = MAX_BLOCKLIST_DOMAINS): Int {
        val capped = HashSet<String>(minOf(domains.size, maxSize).coerceAtLeast(16))
        for (raw in domains) {
            if (capped.size >= maxSize) break
            val norm = normalizeDomain(raw) ?: continue
            capped.add(norm)
        }
        synchronized(lock) {
            blocklistDomains = capped
            blocklistGeneration.incrementAndGet()
        }
        publishSnapshot()
        return capped.size
    }

    /**
     * Atomically replaces the blocklist only if no newer [replaceBlocklistDomains] or
     * [resetForTesting] call happened since [expectedGeneration] was read.
     * Prevents stale background disk loads from clobbering newer in-memory lists.
     */
    fun replaceBlocklistDomainsIfUnchanged(
        domains: Collection<String>,
        expectedGeneration: Long,
        maxSize: Int = MAX_BLOCKLIST_DOMAINS,
    ): Boolean {
        val capped = HashSet<String>(minOf(domains.size, maxSize).coerceAtLeast(16))
        for (raw in domains) {
            if (capped.size >= maxSize) break
            val norm = normalizeDomain(raw) ?: continue
            capped.add(norm)
        }
        val replaced = synchronized(lock) {
            if (blocklistGeneration.get() != expectedGeneration) {
                false
            } else {
                blocklistDomains = capped
                blocklistGeneration.incrementAndGet()
                true
            }
        }
        if (replaced) publishSnapshot()
        return replaced
    }

    fun addAllowDomain(rawDomain: String, context: Context? = prefsContext): Boolean {
        val norm = normalizeDomain(rawDomain) ?: return false
        synchronized(lock) {
            userAllowDomains.add(norm)
            userBlockDomains.remove(norm)
            persistUserListsLocked(context)
        }
        recentBlockedList.removeAll { matchesDomainOrParent(it.domain, setOf(norm)) != null }
        publishSnapshot()
        return true
    }

    fun removeAllowDomain(rawDomain: String, context: Context? = prefsContext) {
        val norm = normalizeDomain(rawDomain) ?: return
        synchronized(lock) {
            userAllowDomains.remove(norm)
            persistUserListsLocked(context)
        }
        publishSnapshot()
    }

    fun addBlockDomain(rawDomain: String, context: Context? = prefsContext): Boolean {
        val norm = normalizeDomain(rawDomain) ?: return false
        synchronized(lock) {
            userBlockDomains.add(norm)
            userAllowDomains.remove(norm)
            persistUserListsLocked(context)
        }
        publishSnapshot()
        return true
    }

    fun removeBlockDomain(rawDomain: String, context: Context? = prefsContext) {
        val norm = normalizeDomain(rawDomain) ?: return
        synchronized(lock) {
            userBlockDomains.remove(norm)
            persistUserListsLocked(context)
        }
        publishSnapshot()
    }

    /**
     * Checks whether [rawDomain] should be blocked.
     * Safe for hot-path packet inspection: O(labels) lookups, no regex, no allocation beyond normalization.
     */
    fun check(rawDomain: String?): DomainCheckResult {
        val norm = normalizeDomain(rawDomain) ?: return DomainCheckResult(
            domain = rawDomain.orEmpty(),
            blocked = false,
            reason = DomainFilterReason.ALLOWED_DEFAULT,
        )
        if (!enabled) {
            return DomainCheckResult(
                domain = norm,
                blocked = false,
                reason = DomainFilterReason.FILTER_DISABLED,
            )
        }
        val allowSnap: Set<String>
        val blockSnap: Set<String>
        val listSnap: Set<String>
        synchronized(lock) {
            allowSnap = userAllowDomains
            blockSnap = userBlockDomains
            listSnap = blocklistDomains
        }

        // User allow list ALWAYS wins over user block list and downloaded lists.
        matchesDomainOrParent(norm, allowSnap)?.let { rule ->
            return DomainCheckResult(
                domain = norm,
                blocked = false,
                reason = DomainFilterReason.USER_ALLOW_LIST,
                matchedRule = rule,
            )
        }
        matchesDomainOrParent(norm, blockSnap)?.let { rule ->
            return DomainCheckResult(
                domain = norm,
                blocked = true,
                reason = DomainFilterReason.USER_BLOCK_LIST,
                matchedRule = rule,
            )
        }
        matchesDomainOrParent(norm, listSnap)?.let { rule ->
            return DomainCheckResult(
                domain = norm,
                blocked = true,
                reason = DomainFilterReason.BLOCKLIST,
                matchedRule = rule,
            )
        }
        return DomainCheckResult(
            domain = norm,
            blocked = false,
            reason = DomainFilterReason.ALLOWED_DEFAULT,
        )
    }

    fun recordBlockedEvent(domain: String, source: String) {
        val norm = normalizeDomain(domain) ?: return
        val today = todayStamp()
        synchronized(lock) {
            if (currentDayStamp != today) {
                currentDayStamp = today
                blockedTodayCounter.set(0L)
            }
        }
        val newToday = blockedTodayCounter.incrementAndGet()
        val newTotal = blockedTotalCounter.incrementAndGet()
        recentBlockedList.add(0, RecentBlockedDomain(norm, System.currentTimeMillis(), source))
        while (recentBlockedList.size > MAX_RECENT_BLOCKED) {
            runCatching { recentBlockedList.removeAt(recentBlockedList.size - 1) }
        }
        prefsContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.putString(KEY_BLOCKED_DAY_STAMP, today)
            ?.putLong(KEY_BLOCKED_TODAY, newToday)
            ?.putLong(KEY_BLOCKED_TOTAL, newTotal)
            ?.apply()
        publishSnapshot()
    }

    fun resetForTesting() {
        synchronized(lock) {
            enabled = false
            blocklistDomains = HashSet()
            blocklistGeneration.incrementAndGet()
            userAllowDomains = LinkedHashSet()
            userBlockDomains = LinkedHashSet()
            currentDayStamp = todayStamp()
            blockedTodayCounter.set(0L)
            blockedTotalCounter.set(0L)
        }
        recentBlockedList.clear()
        prefsContext = null
        publishSnapshot()
    }

    /**
     * Normalizes a hostname for case-insensitive exact/parent matching.
     * Strips trailing dots, trims whitespace, rejects invalid/non-hostname strings.
     */
    fun normalizeDomain(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var s = raw.trim().lowercase(Locale.US)
        while (s.endsWith('.')) s = s.dropLast(1)
        if (s.startsWith("*.")) s = s.substring(2)
        if (s.isEmpty() || s.length > 253) return null
        if (!s.contains('.')) return null
        // Reject IPv4 literals or whitespace/URLs
        if (s.any { it == '/' || it == ':' || it == ' ' || it == '\t' || it == '@' || it == '?' }) return null
        if (s.all { it in '0'..'9' || it == '.' }) return null
        val labels = s.split('.')
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return null
            if (label.startsWith('-') || label.endsWith('-')) return null
            for (ch in label) {
                val ok = (ch in 'a'..'z') || (ch in '0'..'9') || ch == '-' || ch == '_'
                if (!ok) return null
            }
        }
        return s
    }

    /**
     * Returns the matched domain or parent domain rule in [rules], or null.
     * E.g. for "sub.ads.example.com", checks "sub.ads.example.com", "ads.example.com", "example.com".
     */
    fun matchesDomainOrParent(normalizedDomain: String, rules: Set<String>): String? {
        if (rules.isEmpty()) return null
        if (rules.contains(normalizedDomain)) return normalizedDomain
        var dot = normalizedDomain.indexOf('.')
        while (dot >= 0 && dot + 1 < normalizedDomain.length) {
            val parent = normalizedDomain.substring(dot + 1)
            if (parent.contains('.') && rules.contains(parent)) {
                return parent
            }
            dot = normalizedDomain.indexOf('.', dot + 1)
        }
        return null
    }

    /**
     * Parses hosts files (`0.0.0.0 bad.com`, `127.0.0.1 bad.com`), plain domain lists (`bad.com`),
     * and simple adblock domain rules (`||bad.com^`). Skips comments, localhost, and blank lines.
     */
    fun parseBlocklistLines(
        text: String,
        maxEntries: Int = MAX_BLOCKLIST_DOMAINS,
    ): Set<String> {
        val result = LinkedHashSet<String>()
        text.lineSequence().forEach { rawLine ->
            if (result.size >= maxEntries) return result
            val domain = parseSingleBlocklistLine(rawLine) ?: return@forEach
            result.add(domain)
        }
        return result
    }

    fun parseSingleBlocklistLine(rawLine: String): String? {
        var line = rawLine.trim()
        if (line.isEmpty()) return null
        if (line.startsWith('#') || line.startsWith('!') || line.startsWith(';')) return null

        // Strip inline comments
        val hashIdx = line.indexOf('#')
        if (hashIdx >= 0) {
            line = line.substring(0, hashIdx).trim()
            if (line.isEmpty()) return null
        }

        // Adblock syntax: ||domain.example^
        if (line.startsWith("||")) {
            val body = line.substring(2).substringBefore('^').substringBefore('/').substringBefore('$')
            val norm = normalizeDomain(body) ?: return null
            return norm.takeUnless { isLocalOrSinkholeDomain(it) }
        }

        val tokens = line.split(Regex("\\s+")).filter { it.isNotEmpty() }
        val candidate = when {
            tokens.size >= 2 && isSinkholeIp(tokens[0]) -> tokens[1]
            tokens.size == 1 -> tokens[0]
            else -> return null
        }
        val norm = normalizeDomain(candidate) ?: return null
        return norm.takeUnless { isLocalOrSinkholeDomain(it) }
    }

    private fun isSinkholeIp(token: String): Boolean =
        token == "0.0.0.0" || token == "127.0.0.1" || token == "::1" || token == "::"

    private fun isLocalOrSinkholeDomain(domain: String): Boolean =
        domain == "localhost" ||
            domain == "localhost.localdomain" ||
            domain == "broadcasthost" ||
            domain.endsWith(".local") ||
            domain.endsWith(".localhost") ||
            domain.endsWith(".arpa")

    private fun persistUserListsLocked(context: Context?) {
        context?.applicationContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.putStringSet(KEY_USER_ALLOW, HashSet(userAllowDomains))
            ?.putStringSet(KEY_USER_BLOCK, HashSet(userBlockDomains))
            ?.apply()
    }

    private fun publishSnapshot() {
        val (listCount, allowCopy, blockCopy) = synchronized(lock) {
            Triple(blocklistDomains.size, userAllowDomains.toList(), userBlockDomains.toList())
        }
        _snapshot.update {
            DomainFilterSnapshot(
                enabled = enabled,
                blocklistDomainCount = listCount,
                userAllowCount = allowCopy.size,
                userBlockCount = blockCopy.size,
                blockedToday = blockedTodayCounter.get(),
                blockedTotal = blockedTotalCounter.get(),
                recentBlocked = recentBlockedList.toList(),
                userAllowList = allowCopy.sorted(),
                userBlockList = blockCopy.sorted(),
            )
        }
    }

    private fun todayStamp(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
}
