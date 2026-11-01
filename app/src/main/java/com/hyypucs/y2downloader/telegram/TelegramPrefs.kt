package com.hyypucs.y2downloader.telegram

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import java.security.SecureRandom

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

    /** The TDLib database encryption key; created on first call. */
    fun databaseKey(context: Context): ByteArray {
        val p = prefs(context)
        p.getString(KEY_DB_KEY, null)?.let { encoded ->
            runCatching { Base64.decode(encoded, Base64.NO_WRAP) }
                .getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        p.edit().putString(KEY_DB_KEY, Base64.encodeToString(key, Base64.NO_WRAP)).apply()
        return key
    }
}
