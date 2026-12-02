package dev.imirror.desktop

import dev.imirror.desktop.usb.NativeUsbBridge
import dev.imirror.receiver.airplay.handshake.AlacDecoder
import dev.imirror.receiver.airplay.handshake.FairPlay

/**
 * Smoke test invoked in CI (`:desktop:verifyNativeJni`) after building `playfair.dll`, `alac.dll`, and `imirror_usb.dll`.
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

    val usbDevices = NativeUsbBridge.verifyJniLink()
    require(NativeUsbBridge.isAvailable) {
        "imirror_usb.dll failed to load: ${NativeUsbBridge.unavailableReason}"
    }
    println("Verified imirror_usb.dll + libusb0.dll + libusb-1.0.dll JNI link OK (devices=${usbDevices.size})")
}
