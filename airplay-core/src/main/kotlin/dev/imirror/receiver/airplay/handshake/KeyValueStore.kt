package dev.imirror.receiver.airplay.handshake

/**
 * Simple persistent key-value store abstraction for receiver identity, pairing keys,
 * and failed-attempt counters across Android (SharedPreferences) and Windows (properties file).
 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun getInt(key: String, default: Int = 0): Int
    fun putInt(key: String, value: Int)
    fun remove(key: String)
    fun allKeys(): Set<String>
}
