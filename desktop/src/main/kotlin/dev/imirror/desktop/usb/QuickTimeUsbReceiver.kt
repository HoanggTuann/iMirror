package dev.imirror.desktop.usb

import dev.imirror.desktop.media.FfmpegVideoDecoder
import dev.imirror.desktop.media.VideoFrameSink
import dev.imirror.desktop.media.WindowsPcmSink
import dev.imirror.receiver.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

enum class UsbConnectionState {
    NO_DEVICE,
    USB_HOTSPOT_READY,
    NEEDS_DRIVER,
    ACTIVATING,
    STREAMING,
    UNAVAILABLE,
}

data class UsbStatusSnapshot(
    val state: UsbConnectionState = UsbConnectionState.NO_DEVICE,
    val devices: List<NativeUsbDevice> = emptyList(),
    val usbNetworkIps: List<String> = emptyList(),
    val activeSerial: String? = null,
    val activeDeviceName: String? = null,
    val summary: String = "Plug iPhone/iPad via USB for wired mirroring",
    val detail: String? = null,
)

/**
 * Coordinates automatic & manual wired USB iOS screen + audio mirroring using Apple's
 * QuickTime USB bulk protocol alongside USB Network (Personal Hotspot) status diagnostics.
 */
class QuickTimeUsbReceiver(
    private val frameSink: VideoFrameSink,
    private val transport: UsbTransport = NativeUsbBridge,
    private val displayWidth: () -> Int = { 1920 },
    private val displayHeight: () -> Int = { 1200 },
    private val audioEnabledProvider: () -> Boolean = { true },
    private val canAutoStartDirectUsb: () -> Boolean = { true },
    private val onDirectStreamStarted: (String) -> Unit = {},
    private val onDirectStreamStopped: () -> Unit = {},
) {
    private val _status = MutableStateFlow(UsbStatusSnapshot())
    val status: StateFlow<UsbStatusSnapshot> = _status.asStateFlow()

    @Volatile private var monitorJob: Job? = null
    @Volatile private var streamJob: Job? = null
    @Volatile private var activeSession: UsbSessionHandle? = null
    @Volatile private var activeProcessor: QuickTimeMessageProcessor? = null
    @Volatile private var videoDecoder: FfmpegVideoDecoder? = null
    @Volatile private var pcmSink: WindowsPcmSink? = null
    @Volatile private var pcmSampleRate = 0
    @Volatile private var pcmChannels = 0
    @Volatile private var usbNetworkIps: List<String> = emptyList()
    @Volatile private var lastAttemptedSerial: String? = null
    @Volatile private var lastFailedSerial: String? = null
    @Volatile private var lastFailTimeMs: Long = 0L

    private var activeScope: CoroutineScope? = null

    fun start(scope: CoroutineScope) {
        stop()
        activeScope = scope
        monitorJob = scope.launch(Dispatchers.IO) {
            while (isActive) {
                runCatching { pollAndMaybeConnect(scope) }
                    .onFailure { Logger.w("USB poll error: ${it.message}") }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    fun updateUsbNetworkIps(ips: List<String>) {
        usbNetworkIps = ips
        if (streamJob?.isActive != true) {
            refreshDiagnosticsOnly()
        }
    }

    fun connectDirectNow() {
        val scope = activeScope ?: return
        lastFailedSerial = null
        lastAttemptedSerial = null
        scope.launch(Dispatchers.IO) {
            pollAndMaybeConnect(scope, forceRetry = true)
        }
    }

    fun disconnectDirectSession() {
        val hadSession = activeSession != null || activeProcessor != null || streamJob?.isActive == true
        if (!hadSession) {
            releaseMedia()
            return
        }
        Logger.i("Disconnecting direct USB QuickTime session")
        val proc = activeProcessor
        val session = activeSession
        activeProcessor = null
        activeSession = null
        runCatching { proc?.closeSession(800L) }
        runCatching { session?.close() }
        streamJob?.cancel()
        streamJob = null
        releaseMedia()
        onDirectStreamStopped()
    }

    fun refreshDiagnosticsOnly(): UsbStatusSnapshot {
        val devs = transport.listAppleDevices()
        val snap = buildIdleSnapshot(devs)
        _status.value = snap
        return snap
    }

    fun stop() {
        monitorJob?.cancel()
        monitorJob = null
        disconnectDirectSession()
        activeScope = null
    }

    private suspend fun pollAndMaybeConnect(scope: CoroutineScope, forceRetry: Boolean = false) {
        if (streamJob?.isActive == true) return

        val nativeReady = transport.isAvailable
        val devices = if (nativeReady) transport.listAppleDevices() else emptyList()

        // If device was unplugged, allow auto-reconnect immediately next time it plugs in.
        if (devices.none { it.serial == lastFailedSerial }) {
            lastFailedSerial = null
        }

        val readyDevice = devices.firstOrNull { it.canOpen }
        if (readyDevice == null) {
            _status.value = buildIdleSnapshot(devices)
            return
        }

        if (!canAutoStartDirectUsb() && !forceRetry) {
            _status.value = UsbStatusSnapshot(
                state = UsbConnectionState.STREAMING,
                devices = devices,
                usbNetworkIps = usbNetworkIps,
                activeDeviceName = readyDevice.productName,
                summary = "USB device ready (another stream is active)",
            )
            return
        }

        val cooldownElapsed = (System.currentTimeMillis() - lastFailTimeMs) > RETRY_COOLDOWN_MS
        if (!forceRetry && readyDevice.serial == lastFailedSerial && !cooldownElapsed) {
            _status.value = buildIdleSnapshot(devices)
            return
        }

        startDirectSession(scope, readyDevice, devices)
    }

    private suspend fun startDirectSession(
        scope: CoroutineScope,
        initialDevice: NativeUsbDevice,
        initialList: List<NativeUsbDevice>,
    ) {
        lastAttemptedSerial = initialDevice.serial
        var target = initialDevice

        if (!target.isQtActive) {
            _status.value = UsbStatusSnapshot(
                state = UsbConnectionState.ACTIVATING,
                devices = initialList,
                usbNetworkIps = usbNetworkIps,
                activeSerial = target.serial,
                activeDeviceName = target.productName,
                summary = "Enabling QuickTime USB mode on ${target.productName}...",
            )
            Logger.i("Enabling QuickTime USB configuration on ${target.productName} (${target.vidPidHex})")
            val enableRc = transport.enableQtConfig(target.serial)
            if (enableRc < 0) {
                markFailure(target.serial, "Could not activate QuickTime USB config (rc=$enableRc)")
                return
            }

            // Wait up to 6s for iOS to re-enumerate with subclass 0x2A.
            var foundActive: NativeUsbDevice? = null
            for (attempt in 0 until 15) {
                delay(400L)
                val updated = transport.listAppleDevices()
                foundActive = updated.firstOrNull {
                    it.canOpen && it.isQtActive && (it.serial == target.serial || updated.size == 1)
                }
                if (foundActive != null) break
            }
            if (foundActive == null) {
                markFailure(
                    target.serial,
                    "iPhone did not expose QuickTime USB interface. Unlock iPhone and tap 'Trust', or use USB Personal Hotspot."
                )
                return
            }
            target = foundActive
        }

        val (session, openErr) = transport.openQtSession(target.serial)
        if (session == null) {
            markFailure(target.serial, openErr ?: "Failed opening QuickTime USB session")
            return
        }

        val audioEnabled = audioEnabledProvider()
        val mediaConsumer = object : UsbMediaConsumer {
            override fun onVideoConfig(
                spsAnnexB: ByteArray,
                ppsAnnexB: ByteArray,
                width: Int,
                height: Int,
                codec: Int
            ) {
                val existing = videoDecoder
                if (existing == null || !existing.isHealthy) {
                    existing?.release()
                    val dec = FfmpegVideoDecoder(frameSink)
                    dec.initialize(
                        spsAnnexB = spsAnnexB,
                        ppsAnnexB = ppsAnnexB,
                        width = width.coerceAtLeast(720),
                        height = height.coerceAtLeast(1280)
                    )
                    videoDecoder = dec
                } else {
                    if (spsAnnexB.isNotEmpty()) existing.decodeNalUnit(spsAnnexB, 0L)
                    if (ppsAnnexB.isNotEmpty()) existing.decodeNalUnit(ppsAnnexB, 0L)
                }
            }

            override fun onVideoNalUnit(nalAnnexB: ByteArray, ptsUs: Long) {
                var dec = videoDecoder
                if (dec == null) {
                    dec = FfmpegVideoDecoder(frameSink).also {
                        it.initialize(ByteArray(0), ByteArray(0), 1920, 1080)
                    }
                    videoDecoder = dec
                }
                dec.decodeNalUnit(nalAnnexB, ptsUs)
            }

            override fun onAudioConfig(asbd: AudioStreamBasicDescription) {
                if (!audioEnabled) return
                val sr = asbd.sampleRate.toInt().coerceIn(8000, 192000)
                val ch = asbd.channelsPerFrame.coerceIn(1, 2)
                if (pcmSink == null || sr != pcmSampleRate || ch != pcmChannels) {
                    pcmSink?.close()
                    pcmSampleRate = sr
                    pcmChannels = ch
                    pcmSink = WindowsPcmSink(sampleRate = sr, channels = ch, bufferMs = 65)
                }
            }

            override fun onAudioPcm(pcmBytes: ByteArray) {
                if (!audioEnabled) return
                val sink = pcmSink ?: WindowsPcmSink(48000, 2, 65).also {
                    pcmSampleRate = 48000
                    pcmChannels = 2
                    pcmSink = it
                }
                sink.writePcm(pcmBytes)
            }
        }

        val processor = QuickTimeMessageProcessor(
            packetSink = { bytes ->
                val rc = session.writeFrame(bytes, 1500)
                if (rc < 0) {
                    Logger.w("USB write error rc=$rc (len=${bytes.size})")
                }
            },
            mediaConsumer = mediaConsumer,
            displayWidth = displayWidth(),
            displayHeight = displayHeight(),
            audioEnabled = audioEnabled,
        )

        activeSession = session
        activeProcessor = processor
        lastFailedSerial = null

        _status.value = UsbStatusSnapshot(
            state = UsbConnectionState.STREAMING,
            devices = listOf(target),
            usbNetworkIps = usbNetworkIps,
            activeSerial = target.serial,
            activeDeviceName = target.productName,
            summary = "USB streaming: ${target.productName}",
        )
        onDirectStreamStarted("${target.productName} (USB)")

        streamJob = scope.launch(Dispatchers.IO) {
            try {
                Logger.i("QuickTime USB session started with ${target.productName}")
                while (isActive && activeSession === session) {
                    when (val res = session.readFrame(READ_TIMEOUT_MS)) {
                        is UsbReadResult.Frame -> processor.receivePayload(res.payload)
                        is UsbReadResult.Timeout -> continue
                        is UsbReadResult.Error -> {
                            Logger.i("QuickTime USB read loop ended: ${res.message}")
                            break
                        }
                    }
                }
            } finally {
                val wasActive = activeSession === session
                if (wasActive) {
                    activeProcessor = null
                    activeSession = null
                    runCatching { processor.closeSession(600L) }
                    runCatching { session.close() }
                    releaseMedia()
                    _status.value = buildIdleSnapshot(transport.listAppleDevices())
                    onDirectStreamStopped()
                }
            }
        }
    }

    private fun markFailure(serial: String, reason: String) {
        lastFailedSerial = serial
        lastFailTimeMs = System.currentTimeMillis()
        Logger.w("Direct USB setup note: $reason")
        val devices = transport.listAppleDevices()
        val snap = buildIdleSnapshot(devices).copy(detail = reason)
        _status.value = snap
    }

    private fun buildIdleSnapshot(devices: List<NativeUsbDevice>): UsbStatusSnapshot {
        val hotspotIps = usbNetworkIps
        if (hotspotIps.isNotEmpty()) {
            return UsbStatusSnapshot(
                state = UsbConnectionState.USB_HOTSPOT_READY,
                devices = devices,
                usbNetworkIps = hotspotIps,
                summary = "USB Network ready (${hotspotIps.joinToString(", ")}) — tap Screen Mirroring on iPhone",
            )
        }
        if (!transport.isAvailable) {
            return UsbStatusSnapshot(
                state = UsbConnectionState.UNAVAILABLE,
                devices = emptyList(),
                usbNetworkIps = hotspotIps,
                summary = "USB Hotspot ready when connected (direct QuickTime DLL unavailable)",
                detail = transport.unavailableReason,
            )
        }
        if (devices.isEmpty()) {
            return UsbStatusSnapshot(
                state = UsbConnectionState.NO_DEVICE,
                devices = emptyList(),
                usbNetworkIps = emptyList(),
                summary = "No iPhone/iPad detected on USB — plug cable to mirror without Wi-Fi",
            )
        }
        val first = devices.first()
        if (first.canOpen) {
            return UsbStatusSnapshot(
                state = UsbConnectionState.ACTIVATING,
                devices = devices,
                usbNetworkIps = hotspotIps,
                activeSerial = first.serial,
                activeDeviceName = first.productName,
                summary = "${first.productName} ready on USB (${first.backend})",
                detail = first.statusNote,
            )
        }
        return UsbStatusSnapshot(
            state = UsbConnectionState.NEEDS_DRIVER,
            devices = devices,
            usbNetworkIps = hotspotIps,
            activeSerial = first.serial,
            activeDeviceName = first.productName,
            summary = "${first.productName} connected on USB — tap 'USB Setup' to mirror via cable",
            detail = first.statusNote,
        )
    }

    private fun releaseMedia() {
        runCatching { videoDecoder?.release() }
        videoDecoder = null
        runCatching { pcmSink?.close() }
        pcmSink = null
        pcmSampleRate = 0
        pcmChannels = 0
    }

    companion object {
        private const val POLL_INTERVAL_MS = 2000L
        private const val READ_TIMEOUT_MS = 500
        private const val RETRY_COOLDOWN_MS = 10_000L
    }
}
