package dev.imirror.desktop.usb

import dev.imirror.receiver.util.Logger
import dev.imirror.receiver.util.NativeLibraryLoader

data class NativeUsbDevice(
    val serial: String,
    val productName: String,
    val vendorId: Int,
    val productId: Int,
    val backend: String,
    val qtConfigValue: Int,
    val muxConfigValue: Int,
    val canOpen: Boolean,
    val statusNote: String,
) {
    val isQtActive: Boolean get() = qtConfigValue != -1
    val vidPidHex: String get() = "%04X:%04X".format(vendorId, productId)
}

sealed interface UsbReadResult {
    data class Frame(val payload: ByteArray) : UsbReadResult
    data object Timeout : UsbReadResult
    data class Error(val code: Int, val message: String) : UsbReadResult
}

interface UsbSessionHandle {
    fun readFrame(timeoutMs: Int): UsbReadResult
    fun writeFrame(frameWithLengthPrefix: ByteArray, timeoutMs: Int): Int
    fun close()
}

interface UsbTransport {
    val isAvailable: Boolean
    val unavailableReason: String?
    fun listAppleDevices(): List<NativeUsbDevice>
    fun enableQtConfig(serial: String): Int
    fun disableQtConfig(serial: String): Int
    fun openQtSession(serial: String): Pair<UsbSessionHandle?, String?>
}

/**
 * JNI bridge to `imirror_usb.dll` (`libusb-win32` + `libusb-1.0`).
 *
 * Notice native methods deliberately avoid underscores in method names to keep JNI exports unambiguous.
 */
object NativeUsbBridge : UsbTransport {
    @Volatile private var loaded = false
    @Volatile private var attempted = false
    @Volatile private var loadError: String? = null

    @Synchronized
    private fun ensureLoaded(): Boolean {
        if (loaded) return true
        if (attempted) return false
        attempted = true
        return try {
            NativeLibraryLoader.load("imirror_usb")
            loaded = true
            loadError = null
            true
        } catch (e: Throwable) {
            loadError = e.message ?: e::class.java.simpleName
            Logger.w("Native USB bridge (imirror_usb.dll) not loaded: $loadError")
            false
        }
    }

    override val isAvailable: Boolean
        get() = ensureLoaded()

    override val unavailableReason: String?
        get() {
            ensureLoaded()
            return loadError
        }

    override fun listAppleDevices(): List<NativeUsbDevice> {
        if (!ensureLoaded()) return emptyList()
        return runCatching { nativeListAppleDevices()?.toList().orEmpty() }
            .onFailure { Logger.w("nativeListAppleDevices failed: ${it.message}") }
            .getOrDefault(emptyList())
    }

    override fun enableQtConfig(serial: String): Int {
        if (!ensureLoaded()) return -1
        return runCatching { nativeEnableQtConfig(serial) }.getOrDefault(-1)
    }

    override fun disableQtConfig(serial: String): Int {
        if (!ensureLoaded()) return -1
        return runCatching { nativeDisableQtConfig(serial) }.getOrDefault(-1)
    }

    override fun openQtSession(serial: String): Pair<UsbSessionHandle?, String?> {
        if (!ensureLoaded()) return null to (loadError ?: "Native USB library unavailable")
        val errArr = arrayOfNulls<String>(1)
        val ptr = nativeOpenQtSession(serial, errArr)
        if (ptr == 0L) {
            return null to (errArr[0] ?: "Unable to open USB QuickTime session")
        }
        return JniUsbSessionHandle(ptr) to null
    }

    /** Calls `nativeListAppleDevices` directly for CI smoke verification. */
    fun verifyJniLink(): List<NativeUsbDevice> = listAppleDevices()

    private class JniUsbSessionHandle(private var ptr: Long) : UsbSessionHandle {
        private val statusBuf = IntArray(1)

        override fun readFrame(timeoutMs: Int): UsbReadResult {
            val handle = ptr
            if (handle == 0L) return UsbReadResult.Error(-1, "Session closed")
            val bytes = nativeReadFramePacket(handle, timeoutMs, statusBuf)
            val status = statusBuf[0]
            return when {
                status == 0 && bytes != null -> UsbReadResult.Frame(bytes)
                status == 1 -> UsbReadResult.Timeout
                else -> {
                    val msg = runCatching { nativeGetLastError(handle) }.getOrNull().orEmpty()
                    UsbReadResult.Error(status, msg.ifBlank { "USB read stopped (status=$status)" })
                }
            }
        }

        override fun writeFrame(frameWithLengthPrefix: ByteArray, timeoutMs: Int): Int {
            val handle = ptr
            if (handle == 0L) return -1
            return nativeWritePacket(handle, frameWithLengthPrefix, timeoutMs)
        }

        override fun close() {
            val handle = ptr
            ptr = 0L
            if (handle != 0L) {
                runCatching { nativeCloseSession(handle) }
            }
        }
    }

    private external fun nativeListAppleDevices(): Array<NativeUsbDevice>?
    private external fun nativeEnableQtConfig(serial: String): Int
    private external fun nativeDisableQtConfig(serial: String): Int
    private external fun nativeOpenQtSession(serial: String, outError: Array<String?>): Long
    private external fun nativeReadFramePacket(sessionPtr: Long, timeoutMs: Int, statusOut: IntArray): ByteArray?
    private external fun nativeWritePacket(sessionPtr: Long, data: ByteArray, timeoutMs: Int): Int
    private external fun nativeGetLastError(sessionPtr: Long): String
    private external fun nativeCloseSession(sessionPtr: Long)
}
