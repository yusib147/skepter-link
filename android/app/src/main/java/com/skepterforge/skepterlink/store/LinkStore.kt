package com.skepterforge.skepterlink.store

import android.content.Context
import android.content.SharedPreferences
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Persistent state: device identity (fingerprint), pairing PIN, peer record,
 * received links/notes/clipboard/SMS and ANCS diagnostics log.
 * All local only. No account, no cloud.
 */
class LinkStore(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("skepter_link", Context.MODE_PRIVATE)

    val deviceFingerprint: String
        get() {
            var fp = prefs.getString("fingerprint", null)
            if (fp == null) {
                val bytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
                fp = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it) }.take(32)
                prefs.edit().putString("fingerprint", fp).apply()
            }
            return fp
        }

    val pairPin: String
        get() {
            var pin = prefs.getString("pair_pin", null)
            if (pin == null) {
                pin = (1000 + SecureRandom().nextInt(9000)).toString()
                prefs.edit().putString("pair_pin", pin).apply()
            }
            return pin
        }

    var peerFingerprint: String?
        get() = prefs.getString("peer_fingerprint", null)
        set(v) = prefs.edit().putString("peer_fingerprint", v).apply()

    var peerName: String?
        get() = prefs.getString("peer_name", null)
        set(v) = prefs.edit().putString("peer_name", v).apply()

    var peerBattery: Int
        get() = prefs.getInt("peer_battery", -1)
        set(v) = prefs.edit().putInt("peer_battery", v).apply()

    var peerBatteryCharging: Boolean
        get() = prefs.getBoolean("peer_charging", false)
        set(v) = prefs.edit().putBoolean("peer_charging", v).apply()

    var peerLastSeen: Long
        get() = prefs.getLong("peer_last_seen", 0L)
        set(v) = prefs.edit().putLong("peer_last_seen", v).apply()

    var peerIp: String?
        get() = prefs.getString("peer_ip", null)
        set(v) = prefs.edit().putString("peer_ip", v).apply()

    // --- Received items, newest first, capped at 100 entries each. ---
    private fun list(key: String): List<String> =
        prefs.getStringSet(key, emptySet())?.toList() ?: emptyList()

    private fun addToList(key: String, entry: String) {
        val items = (listOf(entry) + list(key)).distinct().take(100)
        prefs.edit().putStringSet(key, items.toSet()).apply()
    }

    fun addLink(url: String, title: String?) =
        addToList("links", "${System.currentTimeMillis()}|${title ?: ""}|$url")

    fun links(): List<String> = list("links").sortedDescending()

    fun addNote(text: String) =
        addToList("notes", "${System.currentTimeMillis()}|$text")

    fun notes(): List<String> = list("notes").sortedDescending()

    fun addSms(from: String, body: String) =
        addToList("sms", "${System.currentTimeMillis()}|$from|$body")

    fun sms(): List<String> = list("sms").sortedDescending()

    var lastClipboard: String?
        get() = prefs.getString("last_clipboard", null)
        set(v) = prefs.edit().putString("last_clipboard", v).apply()

    // --- ANCS diagnostics log (last 50 lines) ---
    fun logAncs(line: String) {
        val stamped = "${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
            .format(java.util.Date())} $line"
        addToList("ancs_log", stamped)
    }

    fun ancsLog(): List<String> = list("ancs_log").sortedDescending().take(50)
}
