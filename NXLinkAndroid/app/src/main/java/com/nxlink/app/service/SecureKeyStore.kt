package com.nxlink.app.service

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object SecureKeyStore {

    private const val ANDROID_KEYSTORE = "AndroidKeyStore"
    private const val KEY_ALIAS = "nxlink_master_wrap_v1"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val PREF_ENC_KEY = "master_key_enc_v1"
    private const val PREF_LEGACY_PLAIN = "master_key_b64"

    fun loadMasterKeyBase64(prefs: SharedPreferences): String? {
        val enc = prefs.getString(PREF_ENC_KEY, null)
        if (!enc.isNullOrBlank()) {
            val decrypted = runCatching { decrypt(enc) }.getOrNull()
            if (!decrypted.isNullOrBlank()) return decrypted
        }
        val legacy = prefs.getString(PREF_LEGACY_PLAIN, null)?.trim()
        if (!legacy.isNullOrBlank()) {
            saveMasterKeyBase64(prefs, legacy)
            return legacy
        }
        return null
    }

    fun saveMasterKeyBase64(prefs: SharedPreferences, base64: String) {
        val trimmed = base64.trim()
        val enc = runCatching { encrypt(trimmed) }.getOrNull()
        if (enc != null) {
            prefs.edit()
                .putString(PREF_ENC_KEY, enc)
                .remove(PREF_LEGACY_PLAIN)
                .apply()
        } else {
            prefs.edit().putString(PREF_LEGACY_PLAIN, trimmed).apply()
        }
    }

    fun clearMasterKey(prefs: SharedPreferences) {
        prefs.edit()
            .remove(PREF_ENC_KEY)
            .remove(PREF_LEGACY_PLAIN)
            .apply()
    }

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        kg.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return kg.generateKey()
    }

    private fun encrypt(plain: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val body = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val out = ByteArray(1 + iv.size + body.size)
        out[0] = iv.size.toByte()
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(body, 0, out, 1 + iv.size, body.size)
        return Base64.encodeToString(out, Base64.NO_WRAP)
    }

    private fun decrypt(encoded: String): String {
        val raw = Base64.decode(encoded, Base64.NO_WRAP)
        val ivLen = raw[0].toInt() and 0xFF
        val iv = raw.copyOfRange(1, 1 + ivLen)
        val body = raw.copyOfRange(1 + ivLen, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(body), Charsets.UTF_8)
    }
}
