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

/**
 * Stores an optional WPA2 passphrase encrypted via a non-exportable AES-256-GCM key
 * held in AndroidKeyStore. Ciphertext + 12-byte GCM IV are written to MODE_PRIVATE
 * SharedPreferences. Keys and passphrases are never logged.
 */
object PassphraseKeystore {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "mt7601u_wpa2_passphrase_key"
    private const val PREFS_NAME = "mt7601u_session_prefs"
    private const val PREF_REMEMBER_ENABLED = "remember_passphrase_enabled"
    private const val PREF_CIPHERTEXT_B64 = "wpa2_passphrase_enc_v1"
    private const val GCM_IV_LEN = 12
    private const val GCM_TAG_BITS = 128

    fun isRememberEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(PREF_REMEMBER_ENABLED, false)

    fun setRememberEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(PREF_REMEMBER_ENABLED, enabled)
            .apply()
        if (!enabled) {
            clearStoredCiphertext(context)
        }
    }

    fun hasSavedPassphrase(context: Context): Boolean =
        !context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_CIPHERTEXT_B64, null)
            .isNullOrBlank()

    fun saveEncrypted(context: Context, passphrase: String): Boolean {
        if (passphrase.isEmpty()) {
            clearStoredCiphertext(context)
            return true
        }
        return runCatching {
            val key = getOrCreateSecretKey()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val plainBytes = passphrase.toByteArray(Charsets.UTF_8)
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
                .putString(PREF_CIPHERTEXT_B64, b64)
                .apply()
            true
        }.getOrDefault(false)
    }

    fun loadDecrypted(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(PREF_REMEMBER_ENABLED, false)) return null
        val b64 = prefs.getString(PREF_CIPHERTEXT_B64, null) ?: return null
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

    fun clearStored(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(PREF_CIPHERTEXT_B64)
            .putBoolean(PREF_REMEMBER_ENABLED, false)
            .apply()
    }

    private fun clearStoredCiphertext(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(PREF_CIPHERTEXT_B64)
            .apply()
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
