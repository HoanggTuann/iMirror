package dev.imirror.receiver.airplay

import dev.imirror.receiver.airplay.handshake.AlacDecoder
import dev.imirror.receiver.util.Logger
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure-JVM legacy RAOP UDP audio packet decryptor + ALAC decoder + decode-health mute gate.
 *
 * Shared by Android's `AudioPlayer` (AudioTrack) and Windows' desktop audio player (SourceDataLine).
 */
class RaopAudioDecoder {

    private val cbcCipher = Cipher.getInstance("AES/CBC/NoPadding")
    private var aesKeySpec: SecretKeySpec? = null
    private var aesIvSpec: IvParameterSpec? = null
    private var alac: AlacDecoder? = null

    @Volatile
    var isInitialized = false
        private set

    private var decodeAttempts = 0
    private var decodeSuccesses = 0
    private var decodeHealthDecided = false
    @Volatile private var muted = false

    fun validateAndInit(
        aesKey: ByteArray?,
        aesIv: ByteArray?,
        sampleRate: Int,
        channels: Int,
        codec: AudioCodec = AudioCodec.UNKNOWN,
        alacFramesPerPacket: Int = 352,
        alacFallbackFactory: (() -> ((ByteArray) -> ByteArray?)?)? = null,
    ) {
        if (isInitialized) {
            Logger.w("RaopAudioDecoder.validateAndInit() called twice — ignoring")
            return
        }

        if (aesKey != null || aesIv != null) {
            require(aesKey != null && aesKey.size == AES_KEY_LENGTH_BYTES) {
                "AES key must be exactly $AES_KEY_LENGTH_BYTES bytes, got ${aesKey?.size}"
            }
            require(aesIv != null && aesIv.size == AES_KEY_LENGTH_BYTES) {
                "AES IV must be exactly $AES_KEY_LENGTH_BYTES bytes, got ${aesIv?.size}"
            }
            aesKeySpec = SecretKeySpec(aesKey, "AES")
            aesIvSpec = IvParameterSpec(aesIv)
            Logger.i("Initializing RaopAudioDecoder (encrypted): ${sampleRate}Hz, $channels channels")
        } else {
            Logger.i("Initializing RaopAudioDecoder (unencrypted): ${sampleRate}Hz, $channels channels")
        }

        if (codec == AudioCodec.ALAC) {
            alac = runCatching {
                AlacDecoder(sampleRate, channels, alacFramesPerPacket)
            }.onFailure { Logger.e("RaopAudioDecoder: ALAC decoder init failed", it) }.getOrNull()
            if (alac == null && alacFallbackFactory != null) {
                fallbackDecode = alacFallbackFactory()
            }
        }

        isInitialized = true
    }

    private var fallbackDecode: ((ByteArray) -> ByteArray?)? = null

    /**
     * Strips the RTP header, AES-128-CBC decrypts the payload, and decodes ALAC to 16-bit PCM.
     * Returns null when the packet should be ignored or muted.
     */
    fun decodeRtpPacket(rtpPacket: ByteArray): ByteArray? {
        if (!isInitialized) {
            Logger.w("decodeRtpPacket() called before initialize")
            return null
        }
        if (rtpPacket.size <= RTP_HEADER_MIN_BYTES) {
            Logger.w("RTP packet too small (${rtpPacket.size} bytes), skipping")
            return null
        }
        if ((rtpPacket[1].toInt() and 0x7F) != AUDIO_PAYLOAD_TYPE) return null

        val encryptedPayload = rtpPacket.copyOfRange(RTP_HEADER_MIN_BYTES, rtpPacket.size)
        val decrypted = decrypt(encryptedPayload)

        val alacDec = alac
        if (alacDec != null) {
            val out = alacDec.decode(decrypted)
            if (!decodeHealthDecided) updateDecodeHealth(out != null)
            if (muted) return null
            return out
        }
        val fb = fallbackDecode
        if (fb != null) {
            val out = fb(decrypted)
            if (!decodeHealthDecided) updateDecodeHealth(out != null)
            if (muted) return null
            return out
        }
        return decrypted
    }

    fun release() {
        runCatching { alac?.close() }
        alac = null
        fallbackDecode = null
        aesKeySpec = null
        aesIvSpec = null
        isInitialized = false
        decodeAttempts = 0
        decodeSuccesses = 0
        decodeHealthDecided = false
        muted = false
    }

    private fun decrypt(data: ByteArray): ByteArray {
        val key = aesKeySpec ?: return data
        val iv = aesIvSpec ?: return data
        val encryptedLen = (data.size / 16) * 16
        if (encryptedLen == 0) return data
        cbcCipher.init(Cipher.DECRYPT_MODE, key, iv)
        val out = data.copyOf()
        cbcCipher.doFinal(data, 0, encryptedLen, out, 0)
        return out
    }

    private fun updateDecodeHealth(success: Boolean) {
        decodeAttempts++
        if (success) decodeSuccesses++
        if (decodeAttempts < DECODE_HEALTH_SAMPLE) return
        decodeHealthDecided = true
        val rate = decodeSuccesses.toDouble() / decodeAttempts
        if (rate < DECODE_HEALTH_MIN_RATE) {
            muted = true
            Logger.w("Audio muted: ALAC decoded only $decodeSuccesses/$decodeAttempts frames — " +
                "stream key looks wrong (likely an unsupported FairPlay v2 mode)")
        } else {
            Logger.i("Audio decode healthy ($decodeSuccesses/$decodeAttempts frames)")
        }
    }

    companion object {
        private const val AES_KEY_LENGTH_BYTES = 16
        private const val RTP_HEADER_MIN_BYTES = 12
        private const val AUDIO_PAYLOAD_TYPE = 96
        private const val DECODE_HEALTH_SAMPLE = 24
        private const val DECODE_HEALTH_MIN_RATE = 0.8
    }
}
