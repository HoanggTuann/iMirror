package dev.imirror.receiver.airplay.handshake

import dev.imirror.receiver.util.Logger
import dev.imirror.receiver.util.NativeLibraryLoader
import java.io.Closeable

/**
 * AlacDecoder — software Apple Lossless (ALAC) decoder via Apple's open-source ALAC library
 * (`libalac.so` on Android, `alac.dll` on Windows).
 */
class AlacDecoder(
    private val sampleRate: Int,
    private val channels: Int,
    private val frameLength: Int,
) : Closeable {

    private var handle: Long = 0
    private val pcmOut = ByteArray(frameLength * channels * 2)

    init {
        ensureNativeLoaded()
        val cookie = buildMagicCookie(sampleRate, channels, frameLength)
        handle = nativeInit(cookie)
        require(handle != 0L) {
            "ALACDecoder.Init failed for ${sampleRate}Hz/${channels}ch/spf=$frameLength"
        }
        Logger.i("ALAC decoder ready: ${sampleRate}Hz, ${channels}ch, frameLength=$frameLength")
    }

    fun decode(frame: ByteArray, length: Int = frame.size): ByteArray? {
        if (handle == 0L) return null
        val n = nativeDecode(handle, frame, length, pcmOut)
        if (n <= 0) return null
        return pcmOut.copyOf(n)
    }

    override fun close() {
        if (handle != 0L) {
            nativeRelease(handle)
            handle = 0
        }
    }

    private external fun nativeInit(magicCookie: ByteArray): Long
    private external fun nativeDecode(handle: Long, input: ByteArray, inputLen: Int, output: ByteArray): Int
    private external fun nativeRelease(handle: Long)

    companion object {
        @Volatile private var nativeLoaded = false

        private fun ensureNativeLoaded() {
            if (!nativeLoaded) synchronized(this) {
                if (!nativeLoaded) {
                    NativeLibraryLoader.load("alac")
                    nativeLoaded = true
                }
            }
        }

        private const val COMPATIBLE_VERSION = 0
        private const val BIT_DEPTH = 16
        private const val PB = 40
        private const val MB = 10
        private const val KB = 14
        private const val MAX_RUN = 255

        fun buildMagicCookie(sampleRate: Int, channels: Int, frameLength: Int): ByteArray {
            val c = ByteArray(24)
            putBE32(c, 0, frameLength)
            c[4] = COMPATIBLE_VERSION.toByte()
            c[5] = BIT_DEPTH.toByte()
            c[6] = PB.toByte()
            c[7] = MB.toByte()
            c[8] = KB.toByte()
            c[9] = channels.toByte()
            putBE16(c, 10, MAX_RUN)
            putBE32(c, 12, 0)
            putBE32(c, 16, 0)
            putBE32(c, 20, sampleRate)
            return c
        }

        private fun putBE16(b: ByteArray, off: Int, v: Int) {
            b[off] = (v ushr 8).toByte()
            b[off + 1] = v.toByte()
        }

        private fun putBE32(b: ByteArray, off: Int, v: Int) {
            b[off] = (v ushr 24).toByte()
            b[off + 1] = (v ushr 16).toByte()
            b[off + 2] = (v ushr 8).toByte()
            b[off + 3] = v.toByte()
        }
    }
}
