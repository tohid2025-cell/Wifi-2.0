package com.example.usb

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.security.SecureRandom
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * UI & summary snapshot for MT7601U dongle MAC address management.
 * The phone's own built-in Wi-Fi MAC is never read, modified, or affected.
 */
data class DongleMacUiState(
    val customMac: String? = null,
    val factoryMac: String? = null,
    val changeOnEveryConnect: Boolean = false,
    val pendingApplyOnNextConnect: Boolean = false,
    val isApplyingToChip: Boolean = false,
    val statusNotice: String? = null,
) {
    val activeMac: String?
        get() = customMac ?: factoryMac

    val isRandomised: Boolean
        get() = customMac != null
}

sealed interface MacRegisterApplyResult {
    data class Verified(
        val mac: String,
        val dw0: Int,
        val dw1: Int,
    ) : MacRegisterApplyResult

    data class Mismatch(
        val mac: String,
        val expectedDw0: Int,
        val readDw0: Int,
        val expectedDw1: Int,
        val readDw1: Int,
    ) : MacRegisterApplyResult

    data class Failed(val reason: String) : MacRegisterApplyResult
}

/**
 * Persists and resolves the optional randomised MAC override for the MT7601U USB dongle only.
 * Factory EEPROM/eFuse bytes are never mutated; only in-memory chipMac resolution and volatile
 * chip MAC registers (MT_MAC_ADDR_DW0 0x1008 / MT_MAC_ADDR_DW1 0x100C) are updated.
 */
object DongleMacManager {

    private const val PREFS_NAME = "dongle_mac_prefs"
    private const val KEY_CUSTOM_MAC_HEX = "custom_mac_hex"
    private const val KEY_FACTORY_EEPROM_MAC_HEX = "factory_eeprom_mac_hex"
    private const val KEY_CHANGE_ON_EVERY_CONNECT = "change_mac_on_every_connect"

    const val PHONE_MAC_UNCHANGED_NOTE =
        "Changes only the MT7601U dongle MAC. Your phone's own MAC is never changed."

    private val secureRandom = SecureRandom()

    @Volatile
    private var overrideMacBytes: ByteArray? = null

    @Volatile
    private var factoryMacBytes: ByteArray? = null

    @Volatile
    private var changeOnEveryConnectFlag: Boolean = false

    private val _state = MutableStateFlow(DongleMacUiState())
    val state: StateFlow<DongleMacUiState> = _state.asStateFlow()

    fun isLocallyAdministered(mac: ByteArray): Boolean =
        mac.size == 6 && ((mac[0].toInt() and 0x02) != 0)

    fun isUnicastAndLocallyAdministered(mac: ByteArray): Boolean =
        Mt7601uMacInitializer.isValidUnicastMac(mac) && isLocallyAdministered(mac)

    fun parseMacHex(macStr: String?): ByteArray? {
        val raw = macStr?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val parts = raw.split(':', '-')
        if (parts.size != 6) return null
        val bytes = ByteArray(6)
        for (i in 0 until 6) {
            val part = parts[i]
            if (part.length != 2) return null
            val parsed = part.toIntOrNull(16) ?: return null
            bytes[i] = parsed.toByte()
        }
        return bytes.takeIf { Mt7601uMacInitializer.isValidUnicastMac(it) }
    }

    /**
     * Generates a 6-byte random IEEE 802 unicast (bit 0 = 0) and locally administered
     * (bit 1 = 1) MAC address, avoiding collisions with [avoidMacs] when possible.
     */
    fun generateRandomLocalUnicastMac(
        avoidMacs: Collection<ByteArray> = emptyList(),
        randomBytesProvider: (ByteArray) -> Unit = { buf -> secureRandom.nextBytes(buf) },
    ): ByteArray {
        var candidate = ByteArray(6)
        repeat(16) {
            val buf = ByteArray(6)
            randomBytesProvider(buf)
            // Clear multicast/group bit (0x01) and set locally administered bit (0x02).
            buf[0] = ((buf[0].toInt() and 0xFC) or 0x02).toByte()
            candidate = buf
            val collides = avoidMacs.any { existing ->
                existing.size == 6 && existing.contentEquals(buf)
            }
            if (!collides && isUnicastAndLocallyAdministered(buf)) {
                return buf
            }
        }
        // Deterministic fallback flip if a test RNG returns identical bytes
        if (avoidMacs.any { it.size == 6 && it.contentEquals(candidate) }) {
            candidate[5] = (candidate[5].toInt() xor 0x01).toByte()
        }
        candidate[0] = ((candidate[0].toInt() and 0xFC) or 0x02).toByte()
        return candidate
    }

    @Synchronized
    fun loadPrefs(context: Context) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedCustom = parseMacHex(prefs.getString(KEY_CUSTOM_MAC_HEX, null))
        val savedFactory = parseMacHex(prefs.getString(KEY_FACTORY_EEPROM_MAC_HEX, null))
        val changeEvery = prefs.getBoolean(KEY_CHANGE_ON_EVERY_CONNECT, false)

        overrideMacBytes = savedCustom
        factoryMacBytes = savedFactory
        changeOnEveryConnectFlag = changeEvery

        _state.value = DongleMacUiState(
            customMac = savedCustom?.let(Mt7601uMacInitializer::formatMacBytes),
            factoryMac = savedFactory?.let(Mt7601uMacInitializer::formatMacBytes),
            changeOnEveryConnect = changeEvery,
            pendingApplyOnNextConnect = false,
            isApplyingToChip = false,
            statusNotice = null,
        )
    }

    @Synchronized
    fun recordFactoryMac(context: Context?, rawMac: ByteArray) {
        if (!Mt7601uMacInitializer.isValidUnicastMac(rawMac)) return
        val copy = rawMac.copyOf()
        val formatted = Mt7601uMacInitializer.formatMacBytes(copy)
        factoryMacBytes = copy
        context?.applicationContext
            ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.putString(KEY_FACTORY_EEPROM_MAC_HEX, formatted)
            ?.apply()
        _state.update { it.copy(factoryMac = formatted) }
    }

    /**
     * Resolves the active dongle MAC without mutating [eepromMac].
     * Returns `(effectiveMacBytes, isRandomisedOverride)`.
     */
    fun resolveEffectiveMac(eepromMac: ByteArray): Pair<ByteArray, Boolean> {
        val override = overrideMacBytes
        return if (override != null && Mt7601uMacInitializer.isValidUnicastMac(override)) {
            override.copyOf() to true
        } else {
            eepromMac.copyOf() to false
        }
    }

    fun currentOverrideMacBytes(): ByteArray? = overrideMacBytes?.copyOf()

    fun currentFactoryMacBytes(): ByteArray? = factoryMacBytes?.copyOf()

    fun isChangeOnEveryConnectEnabled(): Boolean = changeOnEveryConnectFlag

    /**
     * Generates and persists a new random unicast locally administered MAC address.
     * Returns `(previousActiveMac, newMac)`.
     */
    @Synchronized
    fun randomiseNow(context: Context): Pair<String?, String> {
        val prevActive = overrideMacBytes ?: factoryMacBytes
        val prevStr = prevActive?.let(Mt7601uMacInitializer::formatMacBytes)
        val avoid = buildList {
            overrideMacBytes?.let { add(it) }
            factoryMacBytes?.let { add(it) }
        }
        val nextBytes = generateRandomLocalUnicastMac(avoidMacs = avoid)
        val nextStr = Mt7601uMacInitializer.formatMacBytes(nextBytes)
        overrideMacBytes = nextBytes

        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_CUSTOM_MAC_HEX, nextStr)
            .apply()

        _state.update { it.copy(customMac = nextStr) }
        return prevStr to nextStr
    }

    /**
     * Clears any saved custom MAC override so the dongle reverts to its factory EEPROM MAC.
     * Returns `(previousCustomMac, factoryMac)`.
     */
    @Synchronized
    fun restoreOriginal(context: Context): Pair<String?, String?> {
        val prevCustom = overrideMacBytes?.let(Mt7601uMacInitializer::formatMacBytes)
        val factoryStr = factoryMacBytes?.let(Mt7601uMacInitializer::formatMacBytes)
        overrideMacBytes = null

        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_CUSTOM_MAC_HEX)
            .apply()

        _state.update { it.copy(customMac = null) }
        return prevCustom to factoryStr
    }

    @Synchronized
    fun setChangeOnEveryConnect(context: Context, enabled: Boolean) {
        changeOnEveryConnectFlag = enabled
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_CHANGE_ON_EVERY_CONNECT, enabled)
            .apply()
        _state.update { it.copy(changeOnEveryConnect = enabled) }
    }

    /**
     * Rotates the dongle MAC when "Change MAC on every connect" is ON.
     * Returns `(previousMac, newMac)` if rotated, or `null` if disabled.
     */
    @Synchronized
    fun rotateOnConnectIfEnabled(context: Context): Pair<String?, String>? {
        if (!changeOnEveryConnectFlag) return null
        return randomiseNow(context)
    }

    fun setPendingApply(pending: Boolean, notice: String?) {
        _state.update {
            it.copy(
                pendingApplyOnNextConnect = pending,
                statusNotice = notice,
            )
        }
    }

    fun setApplyingToChip(applying: Boolean, notice: String? = _state.value.statusNotice) {
        _state.update {
            it.copy(
                isApplyingToChip = applying,
                statusNotice = notice,
            )
        }
    }

    fun clearPendingFlag() {
        _state.update { it.copy(pendingApplyOnNextConnect = false) }
    }

    /**
     * Programs MT_MAC_ADDR_DW0 (0x1008) and MT_MAC_ADDR_DW1 (0x100C | U2ME_MASK) directly on the
     * attached MT7601U chip and reads both registers back to verify acceptance.
     * Call ONLY when no active session/VPN owns the USB connection.
     */
    fun writeAndVerifyChipMac(
        manager: UsbManager,
        device: UsbDevice,
        macBytes: ByteArray,
    ): MacRegisterApplyResult {
        if (!Mt7601uMacInitializer.isValidUnicastMac(macBytes)) {
            return MacRegisterApplyResult.Failed("Invalid unicast MAC bytes")
        }
        val macStr = Mt7601uMacInitializer.formatMacBytes(macBytes)
        val conn = manager.openDevice(device)
            ?: return MacRegisterApplyResult.Failed("Could not open USB connection to MT7601U")
        val iface = if (device.interfaceCount > 0) device.getInterface(0) else null
        var claimed = false
        return try {
            if (iface != null) {
                claimed = conn.claimInterface(iface, true)
            }
            val expectedDw0 = Mt7601uMacInitializer.buildMacAddrDw0(macBytes)
            val expectedDw1 = Mt7601uMacInitializer.buildMacAddrDw1(macBytes)

            if (!writeReg32(conn, Mt7601uMacInitializer.MT_MAC_ADDR_DW0, expectedDw0)) {
                return MacRegisterApplyResult.Failed("USB control write failed for MT_MAC_ADDR_DW0 (0x1008)")
            }
            if (!writeReg32(conn, Mt7601uMacInitializer.MT_MAC_ADDR_DW1, expectedDw1)) {
                return MacRegisterApplyResult.Failed("USB control write failed for MT_MAC_ADDR_DW1 (0x100C)")
            }

            val readDw0 = readReg32(conn, Mt7601uMacInitializer.MT_MAC_ADDR_DW0)
                ?: return MacRegisterApplyResult.Failed("USB control read-back failed for MT_MAC_ADDR_DW0 (0x1008)")
            val readDw1 = readReg32(conn, Mt7601uMacInitializer.MT_MAC_ADDR_DW1)
                ?: return MacRegisterApplyResult.Failed("USB control read-back failed for MT_MAC_ADDR_DW1 (0x100C)")

            if (readDw0 == expectedDw0 && readDw1 == expectedDw1) {
                MacRegisterApplyResult.Verified(mac = macStr, dw0 = readDw0, dw1 = readDw1)
            } else {
                MacRegisterApplyResult.Mismatch(
                    mac = macStr,
                    expectedDw0 = expectedDw0,
                    readDw0 = readDw0,
                    expectedDw1 = expectedDw1,
                    readDw1 = readDw1,
                )
            }
        } catch (t: Throwable) {
            MacRegisterApplyResult.Failed(t.message ?: t::class.java.simpleName)
        } finally {
            if (claimed && iface != null) {
                runCatching { conn.releaseInterface(iface) }
            }
            runCatching { conn.close() }
        }
    }

    private fun writeReg32(conn: android.hardware.usb.UsbDeviceConnection, offset: Int, value: Int): Boolean {
        val lo = value and 0xFFFF
        val hi = (value ushr 16) and 0xFFFF
        val rLo = conn.controlTransfer(
            Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT,
            Mt7601uProtocol.MT_VEND_WRITE,
            lo,
            offset,
            null,
            0,
            Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
        )
        if (rLo < 0) return false
        val rHi = conn.controlTransfer(
            Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_OUT,
            Mt7601uProtocol.MT_VEND_WRITE,
            hi,
            offset + 2,
            null,
            0,
            Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
        )
        return rHi >= 0
    }

    private fun readReg32(conn: android.hardware.usb.UsbDeviceConnection, offset: Int): Int? {
        val buf = ByteArray(Mt7601uProtocol.MT_VEND_BUF_SIZE)
        val ret = conn.controlTransfer(
            Mt7601uProtocol.BM_REQUEST_TYPE_VENDOR_IN,
            Mt7601uProtocol.MT_VEND_MULTI_READ,
            0x0000,
            offset,
            buf,
            Mt7601uProtocol.MT_VEND_BUF_SIZE,
            Mt7601uProtocol.MT_VEND_REQ_TOUT_MS,
        )
        if (ret != Mt7601uProtocol.MT_VEND_BUF_SIZE) return null
        return Mt7601uProtocol.decodeLe32(buf)
    }

    fun formatSummaryLine(state: DongleMacUiState = _state.value): String {
        val mode = if (state.isRandomised) "Randomised" else "Factory"
        val active = state.activeMac ?: "N/A"
        val factory = state.factoryMac ?: "N/A"
        val rotate = if (state.changeOnEveryConnect) "ON" else "OFF"
        val pending = if (state.pendingApplyOnNextConnect) " | PendingNextConnect=YES" else ""
        return "Dongle MAC: mode=$mode | active=$active | factory=$factory | changeOnEveryConnect=$rotate$pending"
    }

    @Synchronized
    internal fun resetForTests() {
        overrideMacBytes = null
        factoryMacBytes = null
        changeOnEveryConnectFlag = false
        _state.value = DongleMacUiState()
    }
}
