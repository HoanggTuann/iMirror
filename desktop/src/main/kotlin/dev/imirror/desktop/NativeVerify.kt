package dev.imirror.desktop

import dev.imirror.receiver.airplay.handshake.AlacDecoder
import dev.imirror.receiver.airplay.handshake.FairPlay

/**
 * Smoke test invoked in CI (`:desktop:verifyNativeJni`) after building `playfair.dll` and `alac.dll`.
 */
fun main() {
    val alac = AlacDecoder(44100, 2, 352)
    alac.close()
    println("Verified alac.dll JNI init/close OK")

    val fp = FairPlay()
    val p1 = ByteArray(16).apply {
        this[0] = 0x46; this[1] = 0x50; this[2] = 0x4C; this[3] = 0x59
        this[4] = 0x03; this[5] = 0x01; this[6] = 0x02; this[14] = 0x00
    }
    fp.setup(p1)
    val p2 = ByteArray(164).apply {
        this[0] = 0x46; this[1] = 0x50; this[2] = 0x4C; this[3] = 0x59
        this[4] = 0x03
    }
    fp.handshake(p2)
    val key = fp.decrypt(ByteArray(72))
    require(key.size == 16) { "Expected 16-byte FairPlay output, got ${key.size}" }
    println("Verified playfair.dll JNI decrypt OK (${key.size} bytes)")
}
