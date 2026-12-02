package dev.imirror.receiver.airplay.handshake

/**
 * PairingStore — persists the long-term public keys (Ed25519 LTPK) of controllers that completed PIN
 * pair-setup, keyed by their pairing identifier, plus failed-attempt counters.
 */
class PairingStore(private val store: KeyValueStore) {

    fun add(controllerId: String, ltpk: ByteArray) {
        store.putString(KEY_PREFIX + controllerId, hex(ltpk))
    }

    fun get(controllerId: String): ByteArray? =
        store.getString(KEY_PREFIX + controllerId)?.let(::unhex)

    fun remove(controllerId: String) {
        store.remove(KEY_PREFIX + controllerId)
    }

    /** True if any controller is paired (used to decide whether to require pairing at all). */
    fun hasAnyPairing(): Boolean = store.allKeys().any { it.startsWith(KEY_PREFIX) }

    fun failedAttempts(): Int = store.getInt(KEY_FAILS, 0)

    fun recordFailedAttempt(): Int {
        val n = failedAttempts() + 1
        store.putInt(KEY_FAILS, n)
        return n
    }

    fun resetFailedAttempts() {
        store.remove(KEY_FAILS)
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun unhex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    companion object {
        private const val KEY_PREFIX = "ltpk_"
        private const val KEY_FAILS = "pair_failed_attempts"
    }
}
