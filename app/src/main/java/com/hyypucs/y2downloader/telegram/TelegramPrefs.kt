package com.hyypucs.y2downloader.telegram

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Telegram credentials and TDLib database key, held in app-private
 * SharedPreferences. The api_id / api_hash are the owner's own
 * (issued at my.telegram.org for this app) and are never hardcoded
 * in source or written to logs/history; the database encryption key
 * is generated once on first use and stays on the device.
 */
object TelegramPrefs {

    private const val PREFS = "telegram"
    private const val KEY_API_ID = "api_id"
    private const val KEY_API_HASH = "api_hash"
    private const val KEY_DB_KEY = "db_key"

    data class ApiKeys(val apiId: Int, val apiHash: String)

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun apiKeys(context: Context): ApiKeys? {
        val p = prefs(context)
        val id = p.getInt(KEY_API_ID, 0)
        val hash = p.getString(KEY_API_HASH, null)?.trim().orEmpty()
        return if (id > 0 && hash.isNotEmpty()) ApiKeys(id, hash) else null
    }

    fun saveApiKeys(context: Context, apiId: Int, apiHash: String) {
        prefs(context).edit()
            .putInt(KEY_API_ID, apiId)
            .putString(KEY_API_HASH, apiHash.trim())
            .apply()
    }

    /**
     * The TDLib database encryption key; created on first call.
     *
     * The key is stored wrapped by an AES-GCM key that lives in the
     * Android Keystore, so the prefs file alone (next to the
     * database it protects) no longer reveals it. A key stored in
     * the clear by an earlier version is migrated on first read.
     * Devices whose Keystore fails fall back to the previous plain
     * storage rather than locking the user out.
     */
    fun databaseKey(context: Context): ByteArray {
        val p = prefs(context)
        p.getString(KEY_DB_KEY_ENC, null)?.let { enc ->
            val iv = p.getString(KEY_DB_KEY_IV, null)
            if (iv != null) {
                runCatching { unwrap(Base64.decode(enc, Base64.NO_WRAP), Base64.decode(iv, Base64.NO_WRAP)) }
                    .getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
            }
        }
        val legacy = p.getString(KEY_DB_KEY, null)?.let { encoded ->
            runCatching { Base64.decode(encoded, Base64.NO_WRAP) }
                .getOrNull()?.takeIf { it.isNotEmpty() }
        }
        val key = legacy ?: ByteArray(32).also { SecureRandom().nextBytes(it) }
        val wrapped = runCatching { wrap(key) }.getOrNull()
        if (wrapped != null) {
            p.edit()
                .putString(KEY_DB_KEY_ENC, Base64.encodeToString(wrapped.first, Base64.NO_WRAP))
                .putString(KEY_DB_KEY_IV, Base64.encodeToString(wrapped.second, Base64.NO_WRAP))
                .remove(KEY_DB_KEY)
                .commit()
        } else if (legacy == null) {
            p.edit().putString(KEY_DB_KEY, Base64.encodeToString(key, Base64.NO_WRAP)).apply()
        }
        return key
    }

    private const val KEY_DB_KEY_ENC = "db_key_enc"
    private const val KEY_DB_KEY_IV = "db_key_iv"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val WRAP_ALIAS = "y2_tdlib_db_key_wrap"

    private fun wrappingKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (ks.getKey(WRAP_ALIAS, null) as? SecretKey)?.let { return it }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE)
        gen.init(
            KeyGenParameterSpec.Builder(
                WRAP_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    /** Returns (ciphertext, iv). */
    private fun wrap(plain: ByteArray): Pair<ByteArray, ByteArray> {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, wrappingKey())
        return c.doFinal(plain) to c.iv
    }

    private fun unwrap(enc: ByteArray, iv: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, wrappingKey(), GCMParameterSpec(128, iv))
        return c.doFinal(enc)
    }
}
