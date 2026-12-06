package com.formendurance.headunit.sync

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * The phones the rider has allowed to sync with this head unit.
 *
 * Kept in its own preferences file so the lock of the phone link does not depend on, or get
 * wiped with, the ride and settings store. Only a SHA-256 of each phone's secret is stored,
 * never the secret itself, so a copy of this file cannot be replayed as a phone.
 *
 * Honest limit: the phone sends its secret over an unencrypted BLE link the first time it
 * connects (and on every later connection). This keeps strangers' phones out; it does not stop
 * someone who is sniffing the radio at the moment a phone connects.
 */
class PhoneTrust(context: Context) {
    data class TrustedPhone(val phoneId: String, val name: String, val addedAtMs: Long)

    private val prefs = context.applicationContext
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    /** True when [phoneId] was allowed before and [token] is the secret it was allowed with. */
    fun isTrusted(phoneId: String, token: String): Boolean = synchronized(lock) {
        val entry = readAll().firstOrNull { it.getString(KEY_ID) == phoneId } ?: return false
        // Constant-time compare: the hash is not secret, but there is no reason to leak timing.
        MessageDigest.isEqual(
            entry.optString(KEY_HASH).toByteArray(Charsets.UTF_8),
            sha256Hex(token).toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * True once the rider has allowed a Form app from before phones identified themselves. Such an
     * app cannot be told apart from any other, so this lets every older app in, exactly as the
     * unit behaved before approvals existed. It ends when a phone that does identify itself is
     * allowed, because that phone no longer needs it.
     */
    var olderAppsAllowed: Boolean
        get() = prefs.getBoolean(KEY_OLDER_APPS, false)
        set(value) { prefs.edit().putBoolean(KEY_OLDER_APPS, value).apply() }

    /** Remembers this phone. A phone that is already listed has its name and secret replaced. */
    fun trust(phoneId: String, name: String, token: String) = synchronized(lock) {
        val kept = readAll().filter { it.getString(KEY_ID) != phoneId }
        val entry = JSONObject()
            .put(KEY_ID, phoneId)
            .put(KEY_NAME, name)
            .put(KEY_HASH, sha256Hex(token))
            .put(KEY_ADDED, System.currentTimeMillis())
        // Newest last; when full the oldest approval is the one that falls off.
        val all = (kept + entry).takeLast(MAX_PHONES)
        prefs.edit()
            .putString(KEY_PHONES, JSONArray().apply { all.forEach { put(it) } }.toString())
            .putBoolean(KEY_OLDER_APPS, false)
            .apply()
    }

    fun list(): List<TrustedPhone> = synchronized(lock) {
        readAll().map {
            TrustedPhone(it.getString(KEY_ID), it.optString(KEY_NAME), it.optLong(KEY_ADDED))
        }
    }

    /** Every phone has to be approved again on its next connection. */
    fun forgetAll() = synchronized(lock) {
        prefs.edit().remove(KEY_PHONES).remove(KEY_OLDER_APPS).apply()
    }

    private fun readAll(): List<JSONObject> {
        val raw = prefs.getString(KEY_PHONES, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.takeIf { it.has(KEY_ID) && it.has(KEY_HASH) }
            }
        }.getOrDefault(emptyList())
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    companion object {
        private const val PREFS_NAME = "form_phone_trust"
        private const val KEY_PHONES = "phones"
        private const val KEY_OLDER_APPS = "olderAppsAllowed"
        private const val KEY_ID = "phoneId"
        private const val KEY_NAME = "name"
        private const val KEY_HASH = "tokenSha256"
        private const val KEY_ADDED = "addedAtMs"
        private const val MAX_PHONES = 16
    }
}
