package dev.imirror.receiver.airplay.handshake

import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.security.SecureRandom

/**
 * PairingKeys — the receiver's long-lived Ed25519 identity used by AirPlay pair-setup /
 * pair-verify. The 32-byte seed is persisted in [KeyValueStore] so the device keeps a
 * stable identity across restarts (matching RPiPlay/UxPlay behaviour).
 */
class PairingKeys private constructor(private val edPrivate: Ed25519PrivateKeyParameters) {

    /** 32-byte raw Ed25519 public key. */
    val edPublic: ByteArray by lazy { edPrivate.generatePublicKey().encoded }

    /** Ed25519 signature (64 bytes) over [message]. */
    fun sign(message: ByteArray): ByteArray = Ed25519Signer().run {
        init(true, edPrivate)
        update(message, 0, message.size)
        generateSignature()
    }

    companion object {
        private const val KEY_SEED = "pairing_ed25519_seed"

        @Volatile private var instance: PairingKeys? = null

        fun get(store: KeyValueStore): PairingKeys =
            instance ?: synchronized(this) { instance ?: load(store).also { instance = it } }

        /** Builds keys from a raw 32-byte Ed25519 seed (used by tests). */
        fun create(seed: ByteArray): PairingKeys =
            PairingKeys(Ed25519PrivateKeyParameters(seed, 0))

        private fun load(store: KeyValueStore): PairingKeys {
            val seed = store.getString(KEY_SEED)?.let(::hexToBytes)
                ?: ByteArray(32).also {
                    SecureRandom().nextBytes(it)
                    store.putString(KEY_SEED, bytesToHex(it))
                }
            return create(seed)
        }

        private fun bytesToHex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
        private fun hexToBytes(s: String): ByteArray =
            ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
