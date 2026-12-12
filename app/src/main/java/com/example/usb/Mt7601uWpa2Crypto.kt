package com.example.usb

import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

data class Wpa2Ptk(
    val kck: ByteArray,
    val kek: ByteArray,
    val tk: ByteArray,
    val raw48: ByteArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Wpa2Ptk) return false
        return kck.contentEquals(other.kck) &&
            kek.contentEquals(other.kek) &&
            tk.contentEquals(other.tk) &&
            raw48.contentEquals(other.raw48)
    }

    override fun hashCode(): Int {
        var result = kck.contentHashCode()
        result = 31 * result + kek.contentHashCode()
        result = 31 * result + tk.contentHashCode()
        result = 31 * result + raw48.contentHashCode()
        return result
    }
}

data class Wpa2CryptoSelfTestCheck(
    val name: String,
    val passed: Boolean,
    val detail: String,
)

data class Wpa2CryptoSelfTestResult(
    val checks: List<Wpa2CryptoSelfTestCheck>,
    val allPassed: Boolean,
    val elapsedMs: Long,
    val summaryHeadline: String,
)

/**
 * Pure WPA2-PSK (RSN / IEEE 802.11i-2004) cryptographic primitives using only JDK
 * javax.crypto / java.security APIs. No USB, no dongle, no TX.
 */
object Mt7601uWpa2Crypto {

    const val PBKDF2_ITERATIONS = 4096
    const val PMK_LENGTH_BYTES = 32
    const val PTK_CCMP_LENGTH_BYTES = 48
    const val KCK_LENGTH_BYTES = 16
    const val KEK_LENGTH_BYTES = 16
    const val TK_LENGTH_BYTES = 16
    const val EAPOL_MIC_LENGTH_BYTES = 16
    const val PAIRWISE_KEY_EXPANSION_LABEL = "Pairwise key expansion"

    /**
     * Derives the 32-byte PMK via PBKDF2-HMAC-SHA1 (4096 iterations).
     *
     * IMPORTANT: [ssidBytes] MUST be the exact raw SSID bytes from the beacon
     * (including any trailing whitespace). NEVER trim [ssidBytes] here.
     */
    fun pmk(passphrase: String, ssidBytes: ByteArray): ByteArray {
        require(ssidBytes.isNotEmpty()) { "ssidBytes must not be empty" }
        val spec = PBEKeySpec(
            passphrase.toCharArray(),
            ssidBytes.copyOf(),
            PBKDF2_ITERATIONS,
            PMK_LENGTH_BYTES * 8,
        )
        return try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
                .generateSecret(spec)
                .encoded
        } finally {
            spec.clearPassword()
        }
    }

    /**
     * IEEE 802.11i-2004 Clause 8.5.1.1 / Annex H.3 PRF-X:
     *   for i = 0, 1, ...:
     *     R ||= HMAC-SHA1(key, label_ascii || 0x00 || data || i)
     * Truncated to [outputBytes].
     */
    fun prf(
        key: ByteArray,
        label: String,
        data: ByteArray,
        outputBytes: Int,
    ): ByteArray {
        require(key.isNotEmpty()) { "PRF key must not be empty" }
        require(outputBytes > 0) { "outputBytes must be positive" }

        val labelBytes = label.toByteArray(Charsets.US_ASCII)
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(key, "HmacSHA1"))

        val out = ByteArray(outputBytes)
        var offset = 0
        var counter = 0
        while (offset < outputBytes) {
            require(counter <= 0xFF) { "PRF output too large" }
            mac.reset()
            mac.update(labelBytes)
            mac.update(0.toByte())
            mac.update(data)
            mac.update(counter.toByte())
            val block = mac.doFinal()
            val copyLen = minOf(block.size, outputBytes - offset)
            System.arraycopy(block, 0, out, offset, copyLen)
            offset += copyLen
            counter++
        }
        return out
    }

    /**
     * IEEE 802.11i-2004 PRF-384 (48 bytes) Pairwise Transient Key derivation:
     *   PTK = PRF-384(PMK, "Pairwise key expansion",
     *                 min(AA, SPA) || max(AA, SPA) || min(ANonce, SNonce) || max(ANonce, SNonce))
     * Splits into KCK (16B), KEK (16B), TK (16B).
     */
    fun ptk(
        pmk: ByteArray,
        aa: ByteArray,
        spa: ByteArray,
        anonce: ByteArray,
        snonce: ByteArray,
    ): Wpa2Ptk {
        require(pmk.size == PMK_LENGTH_BYTES) { "pmk must be 32 bytes (was ${pmk.size})" }
        require(aa.size == 6) { "aa must be 6 bytes (was ${aa.size})" }
        require(spa.size == 6) { "spa must be 6 bytes (was ${spa.size})" }
        require(anonce.size == 32) { "anonce must be 32 bytes (was ${anonce.size})" }
        require(snonce.size == 32) { "snonce must be 32 bytes (was ${snonce.size})" }

        val (minMac, maxMac) = minMaxUnsigned(aa, spa)
        val (minNonce, maxNonce) = minMaxUnsigned(anonce, snonce)

        val data = ByteArray(6 + 6 + 32 + 32)
        System.arraycopy(minMac, 0, data, 0, 6)
        System.arraycopy(maxMac, 0, data, 6, 6)
        System.arraycopy(minNonce, 0, data, 12, 32)
        System.arraycopy(maxNonce, 0, data, 44, 32)

        val raw = prf(
            key = pmk,
            label = PAIRWISE_KEY_EXPANSION_LABEL,
            data = data,
            outputBytes = PTK_CCMP_LENGTH_BYTES,
        )
        return Wpa2Ptk(
            kck = raw.copyOfRange(0, KCK_LENGTH_BYTES),
            kek = raw.copyOfRange(KCK_LENGTH_BYTES, KCK_LENGTH_BYTES + KEK_LENGTH_BYTES),
            tk = raw.copyOfRange(KCK_LENGTH_BYTES + KEK_LENGTH_BYTES, PTK_CCMP_LENGTH_BYTES),
            raw48 = raw,
        )
    }

    /**
     * EAPOL-Key MIC for key descriptor version 2 (WPA2-CCMP):
     * HMAC-SHA1(KCK, eapolFrameWithZeroedMic) truncated to 16 bytes.
     */
    fun eapolMic(kck: ByteArray, eapolFrameWithZeroedMic: ByteArray): ByteArray {
        require(kck.size == KCK_LENGTH_BYTES) { "kck must be 16 bytes (was ${kck.size})" }
        val mac = Mac.getInstance("HmacSHA1")
        mac.init(SecretKeySpec(kck, "HmacSHA1"))
        return mac.doFinal(eapolFrameWithZeroedMic).copyOf(EAPOL_MIC_LENGTH_BYTES)
    }

    internal fun compareUnsignedBytes(a: ByteArray, b: ByteArray): Int {
        val minLen = minOf(a.size, b.size)
        for (i in 0 until minLen) {
            val av = a[i].toInt() and 0xFF
            val bv = b[i].toInt() and 0xFF
            if (av != bv) return av - bv
        }
        return a.size - b.size
    }

    private fun minMaxUnsigned(a: ByteArray, b: ByteArray): Pair<ByteArray, ByteArray> {
        return if (compareUnsignedBytes(a, b) <= 0) a to b else b to a
    }

    fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").replace(":", "").trim()
        require(clean.length % 2 == 0) { "Odd hex length: ${clean.length}" }
        return ByteArray(clean.length / 2) { idx ->
            clean.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
        }
    }

    /**
     * Runs the in-app WPA2-PSK self-test checks (same verified IEEE 802.11i-2004 Annex H
     * vectors and invariant checks as unit tests). Pure computation, zero USB I/O.
     */
    fun runSelfTest(): Wpa2CryptoSelfTestResult {
        val t0 = System.currentTimeMillis()
        val checks = mutableListOf<Wpa2CryptoSelfTestCheck>()

        fun checkVector(
            name: String,
            actual: ByteArray,
            expectedHex: String,
        ) {
            val actualHex = toHex(actual)
            val pass = actualHex == expectedHex
            checks += Wpa2CryptoSelfTestCheck(
                name = name,
                passed = pass,
                detail = if (pass) {
                    "match=${actualHex.take(16)}..."
                } else {
                    "got=$actualHex expected=$expectedHex"
                },
            )
        }

        // Official IEEE 802.11i-2004 PBKDF2-HMAC-SHA1 Test Vectors
        checkVector(
            name = "802.11i PBKDF2 #1 (\"password\" / \"IEEE\")",
            actual = pmk("password", "IEEE".toByteArray(Charsets.US_ASCII)),
            expectedHex = "f42c6fc52df0ebef9ebb4b90b38a5f902e83fe1b135a70e23aed762e9710a12e",
        )
        checkVector(
            name = "802.11i PBKDF2 #2 (\"ThisIsAPassword\" / \"ThisIsASSID\")",
            actual = pmk("ThisIsAPassword", "ThisIsASSID".toByteArray(Charsets.US_ASCII)),
            expectedHex = "0dc0d6eb90555ed6419756b9a15ec3e3209b63df707dd508d14581f8982721af",
        )
        checkVector(
            name = "802.11i PBKDF2 #3 (32x'a' / 32x'Z')",
            actual = pmk("a".repeat(32), "Z".repeat(32).toByteArray(Charsets.US_ASCII)),
            expectedHex = "becb93866bb8c3832cb777c2f559807c8c59afcb6eae734885001300a981cc62",
        )

        // Exact SSID bytes sensitivity check (trailing space must NOT be trimmed)
        val pmkNoSpace = pmk("testpass123", "Tawhid".toByteArray(Charsets.UTF_8))
        val pmkWithSpace = pmk("testpass123", "Tawhid ".toByteArray(Charsets.UTF_8))
        val spaceDiffPass = !pmkNoSpace.contentEquals(pmkWithSpace)
        checks += Wpa2CryptoSelfTestCheck(
            name = "SSID trailing space preserved (no trim)",
            passed = spaceDiffPass,
            detail = if (spaceDiffPass) {
                "\"Tawhid\"=${toHex(pmkNoSpace).take(12)} != \"Tawhid \"=${toHex(pmkWithSpace).take(12)}"
            } else {
                "ERROR: both produced ${toHex(pmkNoSpace)}"
            },
        )

        // Official IEEE 802.11i-2004 Annex H PRF-512 & PRF-384 test vector
        val prfKey = ByteArray(20) { 0x0B.toByte() }
        val prfData = "Hi There".toByteArray(Charsets.US_ASCII)
        val expectedPrf512 =
            "bcd4c650b30b9684951829e0d75f9d54b862175ed9f00606e17d8da35402ffee" +
                "75df78c3d31e0f889f012120c0862beb67753e7439ae242edb8373698356cf5a"
        checkVector(
            name = "802.11i Annex H PRF-512 (0x0b*20, \"prefix\", \"Hi There\")",
            actual = prf(prfKey, "prefix", prfData, 64),
            expectedHex = expectedPrf512,
        )
        checkVector(
            name = "802.11i Annex H PRF-384 (first 48B)",
            actual = prf(prfKey, "prefix", prfData, 48),
            expectedHex = expectedPrf512.substring(0, 96),
        )

        // PTK PRF-384 structure, unsigned min/max ordering & KCK/KEK/TK split check
        val aa = hexToBytes("704f57556e88")
        val spa = hexToBytes("801122334455") // note 0x80 > 0x70 unsigned (negative if signed!)
        val anonce = ByteArray(32) { i -> (0xA0 + i).toByte() }
        val snonce = ByteArray(32) { i -> (0x10 + i).toByte() }
        val ptkForward = ptk(pmkWithSpace, aa, spa, anonce, snonce)
        val ptkSwapped = ptk(pmkWithSpace, spa, aa, snonce, anonce)
        val ptkManualRef = prf(
            key = pmkWithSpace,
            label = PAIRWISE_KEY_EXPANSION_LABEL,
            data = aa + spa + snonce + anonce, // unsigned min(aa,spa)=aa, min(anonce,snonce)=snonce
            outputBytes = 48,
        )
        val ptkPass = ptkForward == ptkSwapped &&
            ptkForward.raw48.contentEquals(ptkManualRef) &&
            (ptkForward.kck + ptkForward.kek + ptkForward.tk).contentEquals(ptkForward.raw48)
        checks += Wpa2CryptoSelfTestCheck(
            name = "PTK PRF-384 unsigned min/max + 16/16/16 split",
            passed = ptkPass,
            detail = if (ptkPass) {
                "KCK=${toHex(ptkForward.kck).take(12)}.. KEK=${toHex(ptkForward.kek).take(12)}.. TK=${toHex(ptkForward.tk).take(12)}.."
            } else {
                "PTK mismatch or ordering check failed"
            },
        )

        // EAPOL MIC (HMAC-SHA1 truncated to 16B) verified against RFC 2202 Case 2 prefix
        val rfcKey16 = "Jefe".toByteArray(Charsets.US_ASCII).copyOf(16) // zero-padded 16B KCK
        val micZeroPaddedCheck = run {
            // Standard HMAC-SHA1 pads keys shorter than block size with zeros anyway,
            // so 16-byte zero-padded "Jefe" produces identical HMAC-SHA1 as 4-byte "Jefe"!
            val mic = eapolMic(rfcKey16, "what do ya want for nothing?".toByteArray(Charsets.US_ASCII))
            val expectedMicHex = "effcdf6ae5eb2fa2d27416d5f184df9c" // first 16B of RFC 2202 Case 2
            val pass = mic.size == 16 && toHex(mic) == expectedMicHex
            Wpa2CryptoSelfTestCheck(
                name = "EAPOL MIC HMAC-SHA1-128 (RFC 2202 Case 2 prefix)",
                passed = pass,
                detail = if (pass) "mic=${toHex(mic)}" else "got=${toHex(mic)} expected=$expectedMicHex",
            )
        }
        checks += micZeroPaddedCheck

        val elapsedMs = System.currentTimeMillis() - t0
        val passedCount = checks.count { it.passed }
        val allPassed = passedCount == checks.size
        return Wpa2CryptoSelfTestResult(
            checks = checks,
            allPassed = allPassed,
            elapsedMs = elapsedMs,
            summaryHeadline = if (allPassed) {
                "PASS ($passedCount/${checks.size} checks in ${elapsedMs}ms)"
            } else {
                "FAIL ($passedCount/${checks.size} passed in ${elapsedMs}ms)"
            },
        )
    }
}
