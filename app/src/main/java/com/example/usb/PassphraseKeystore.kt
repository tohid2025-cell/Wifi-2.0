package com.example.usb

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

/**
 * Stores Wi-Fi SSID + WPA2 passphrases encrypted via a non-exportable AES-256-GCM key
 * held in AndroidKeyStore. Ciphertext + 12-byte GCM IV are written to MODE_PRIVATE
 * SharedPreferences. Keys and passphrases are never logged.
 */
object PassphraseKeystore {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "mt7601u_wpa2_passphrase_key"
    private const val PREFS_NAME = "mt7601u_session_prefs"
    private const val PREF_REMEMBER_ENABLED = "remember_passphrase_enabled"
    private const val PREF_CIPHERTEXT_B64 = "wpa2_passphrase_enc_v1"
    private const val PREF_VAULT_CIPHERTEXT_B64 = "wpa2_vault_enc_v2"
    private const val PREF_STICKY_RESTORE_CIPHERTEXT_B64 = "wpa2_sticky_restore_enc_v1"
    private const val JSON_KEY_LAST_SSID = "lastSsid"
    private const val JSON_KEY_NETWORKS = "networks"
    private const val JSON_KEY_STICKY_SSID = "ssid"
    private const val JSON_KEY_STICKY_PASS = "pass"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    data class SavedWifiVault(
        val lastSsid: String? = null,
        val credentialsBySsid: Map<String, String> = emptyMap(),
    )

    fun isRememberEnabled(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return if (prefs.contains(PREF_REMEMBER_ENABLED)) {
            prefs.getBoolean(PREF_REMEMBER_ENABLED, true)
        } else {
            true
        }
    }

    fun setRememberEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_REMEMBER_ENABLED, enabled)
            .apply()
        if (!enabled) {
            clearStoredCiphertext(context)
        }
    }

    fun hasSavedPassphrase(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return !prefs.getString(PREF_CIPHERTEXT_B64, null).isNullOrBlank() ||
            !prefs.getString(PREF_VAULT_CIPHERTEXT_B64, null).isNullOrBlank()
    }

    fun saveEncrypted(context: Context, passphrase: String): Boolean {
        if (passphrase.isEmpty()) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(PREF_CIPHERTEXT_B64)
                .apply()
            return true
        }
        return encryptStringToPref(context, PREF_CIPHERTEXT_B64, passphrase)
    }

    fun loadDecrypted(context: Context): String? {
        if (!isRememberEnabled(context)) return null
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val b64 = prefs.getString(PREF_CIPHERTEXT_B64, null) ?: return null
        return decryptPrefString(b64)
    }

    fun saveNetworkCredentials(context: Context, ssid: String, passphrase: String): Boolean {
        val cleanSsid = ssid.trim()
        if (cleanSsid.isEmpty()) return false
        val current = loadSavedVaultInternal(context)
        val updatedMap = current.credentialsBySsid.toMutableMap()
        if (passphrase.isEmpty()) {
            updatedMap.remove(cleanSsid)
        } else {
            updatedMap[cleanSsid] = passphrase
            saveEncrypted(context, passphrase)
        }
        val ok = saveVaultInternal(
            context = context,
            vault = SavedWifiVault(lastSsid = cleanSsid, credentialsBySsid = updatedMap),
        )
        return ok
    }

    fun saveLastSelectedSsid(context: Context, ssid: String): Boolean {
        val cleanSsid = ssid.trim()
        if (cleanSsid.isEmpty() || !isRememberEnabled(context)) return false
        val current = loadSavedVaultInternal(context)
        return saveVaultInternal(
            context = context,
            vault = current.copy(lastSsid = cleanSsid),
        )
    }

    fun getSavedPassphrase(context: Context, ssid: String): String? {
        if (!isRememberEnabled(context)) return null
        val cleanSsid = ssid.trim()
        if (cleanSsid.isEmpty()) return null
        return loadSavedVault(context).credentialsBySsid[cleanSsid]
    }

    fun getSavedSsids(context: Context): Set<String> {
        if (!isRememberEnabled(context)) return emptySet()
        return loadSavedVault(context).credentialsBySsid.keys
    }

    fun loadSavedVault(context: Context): SavedWifiVault {
        if (!isRememberEnabled(context)) return SavedWifiVault()
        return loadSavedVaultInternal(context)
    }

    fun saveStickyRestorePassphrase(context: Context, ssid: String, passphraseChars: CharArray): Boolean {
        val cleanSsid = ssid.trim()
        if (cleanSsid.isEmpty() || passphraseChars.isEmpty()) return false
        val root = JSONObject().apply {
            put(JSON_KEY_STICKY_SSID, cleanSsid)
            put(JSON_KEY_STICKY_PASS, String(passphraseChars))
        }
        return encryptStringToPref(context, PREF_STICKY_RESTORE_CIPHERTEXT_B64, root.toString())
    }

    fun loadStickyRestorePassphrase(context: Context, expectedSsid: String): CharArray? {
        val cleanSsid = expectedSsid.trim()
        if (cleanSsid.isEmpty()) return null
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val b64 = prefs.getString(PREF_STICKY_RESTORE_CIPHERTEXT_B64, null)
        if (!b64.isNullOrBlank()) {
            val jsonStr = decryptPrefString(b64)
            if (!jsonStr.isNullOrBlank()) {
                val parsed = runCatching {
                    val root = JSONObject(jsonStr)
                    val s = root.optString(JSON_KEY_STICKY_SSID, "")
                    val p = root.optString(JSON_KEY_STICKY_PASS, "")
                    if (s == cleanSsid && p.length in 8..63) p.toCharArray() else null
                }.getOrNull()
                if (parsed != null) return parsed
            }
        }
        val fromVault = getSavedPassphrase(context, cleanSsid) ?: loadDecrypted(context)
        return fromVault?.takeIf { it.length in 8..63 }?.toCharArray()
    }

    fun clearStickyRestorePassphrase(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(PREF_STICKY_RESTORE_CIPHERTEXT_B64)
            .apply()
    }

    fun clearStored(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(PREF_CIPHERTEXT_B64)
            .remove(PREF_VAULT_CIPHERTEXT_B64)
            .remove(PREF_STICKY_RESTORE_CIPHERTEXT_B64)
            .putBoolean(PREF_REMEMBER_ENABLED, false)
            .apply()
    }

    private fun clearStoredCiphertext(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(PREF_CIPHERTEXT_B64)
            .remove(PREF_VAULT_CIPHERTEXT_B64)
            .apply()
    }

    private fun loadSavedVaultInternal(context: Context): SavedWifiVault {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val b64 = prefs.getString(PREF_VAULT_CIPHERTEXT_B64, null) ?: return SavedWifiVault()
        val jsonStr = decryptPrefString(b64) ?: return SavedWifiVault()
        return runCatching {
            val root = JSONObject(jsonStr)
            val lastSsid = root.optString(JSON_KEY_LAST_SSID, "").takeIf { it.isNotBlank() }
            val networksObj = root.optJSONObject(JSON_KEY_NETWORKS)
            val map = linkedMapOf<String, String>()
            if (networksObj != null) {
                val keys = networksObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = networksObj.optString(key, "")
                    if (key.isNotBlank() && value.isNotEmpty()) {
                        map[key] = value
                    }
                }
            }
            SavedWifiVault(lastSsid = lastSsid, credentialsBySsid = map)
        }.getOrDefault(SavedWifiVault())
    }

    private fun saveVaultInternal(context: Context, vault: SavedWifiVault): Boolean {
        val root = JSONObject()
        if (!vault.lastSsid.isNullOrBlank()) {
            root.put(JSON_KEY_LAST_SSID, vault.lastSsid)
        }
        val nets = JSONObject()
        vault.credentialsBySsid.forEach { (ssid, pass) ->
            if (ssid.isNotBlank() && pass.isNotEmpty()) {
                nets.put(ssid, pass)
            }
        }
        root.put(JSON_KEY_NETWORKS, nets)
        return encryptStringToPref(context, PREF_VAULT_CIPHERTEXT_B64, root.toString())
    }

    private fun encryptStringToPref(context: Context, prefKey: String, plaintext: String): Boolean {
        return runCatching {
            val key = getOrCreateSecretKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val plainBytes = plaintext.toByteArray(Charsets.UTF_8)
            val ct = try {
                cipher.doFinal(plainBytes)
            } finally {
                plainBytes.fill(0)
            }
            val combined = ByteArray(iv.size + ct.size)
            iv.copyInto(combined, destinationOffset = 0)
            ct.copyInto(combined, destinationOffset = iv.size)
            val b64 = Base64.encodeToString(combined, Base64.NO_WRAP)
            combined.fill(0)
            ct.fill(0)
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(prefKey, b64)
                .apply()
            true
        }.getOrDefault(false)
    }

    private fun decryptPrefString(b64: String): String? {
        return runCatching {
            val combined = Base64.decode(b64, Base64.NO_WRAP)
            if (combined.size <= GCM_IV_LEN) {
                combined.fill(0)
                return null
            }
            val iv = combined.copyOfRange(0, GCM_IV_LEN)
            val ct = combined.copyOfRange(GCM_IV_LEN, combined.size)
            combined.fill(0)
            val key = getExistingSecretKey() ?: run {
                iv.fill(0)
                ct.fill(0)
                return null
            }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            iv.fill(0)
            val plain = try {
                cipher.doFinal(ct)
            } finally {
                ct.fill(0)
            }
            try {
                String(plain, Charsets.UTF_8)
            } finally {
                plain.fill(0)
            }
        }.getOrNull()
    }

    private fun getExistingSecretKey(): SecretKey? {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        return ks.getKey(KEY_ALIAS, null) as? SecretKey
    }

    private fun getOrCreateSecretKey(): SecretKey {
        getExistingSecretKey()?.let { return it }
        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }
}
