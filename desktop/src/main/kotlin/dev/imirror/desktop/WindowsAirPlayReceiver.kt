package dev.imirror.desktop

import dev.imirror.desktop.media.DesktopMirrorAudioOutput
import dev.imirror.desktop.media.DesktopRaopAudioPlayer
import dev.imirror.desktop.media.DoubleBufferedFrameHolder
import dev.imirror.desktop.media.FfmpegVideoDecoder
import dev.imirror.desktop.media.WindowsUrlVideoPlayer
import dev.imirror.desktop.usb.QuickTimeUsbReceiver
import dev.imirror.desktop.usb.UsbStatusSnapshot
import dev.imirror.receiver.airplay.NowPlayingInfo
import dev.imirror.receiver.airplay.PhotoImageType
import dev.imirror.receiver.airplay.RtspHandler
import dev.imirror.receiver.airplay.SessionDescription
import dev.imirror.receiver.airplay.StreamStats
import dev.imirror.receiver.airplay.TimingHandler
import dev.imirror.receiver.airplay.handshake.AirPlayNtpClient
import dev.imirror.receiver.airplay.handshake.AudioStreamServer
import dev.imirror.receiver.airplay.handshake.BufferedAudioServer
import dev.imirror.receiver.airplay.handshake.MirrorStreamServer
import dev.imirror.receiver.airplay.handshake.PairingKeys
import dev.imirror.receiver.airplay.handshake.PairingStore
import dev.imirror.receiver.service.ProtocolState
import dev.imirror.receiver.util.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.awt.GraphicsEnvironment
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

data class PhotoFrameData(
    val bytes: ByteArray,
    val imageType: PhotoImageType,
)

data class DesktopUiState(
    val protocolState: ProtocolState = ProtocolState.DISABLED,
    val registeredName: String = "",
    val lanAddresses: List<String> = emptyList(),
    val senderName: String = "AirPlay Sender",
    val photo: PhotoFrameData? = null,
    val nowPlaying: NowPlayingInfo? = null,
    val pairingPin: String? = null,
    val hasVideoStream: Boolean = false,
    val errorMessage: String? = null,
    val usbStatus: UsbStatusSnapshot = UsbStatusSnapshot(),
)

/**
 * Coordinates the AirPlay 2 & RAOP receiver pipeline for Windows.
 */
class WindowsAirPlayReceiver(
    private val settingsRepo: DesktopSettingsRepository = DesktopSettingsRepository(),
    val frameHolder: DoubleBufferedFrameHolder = DoubleBufferedFrameHolder(),
) {
    private val identityStore = DesktopAppStorage.identityStore()
    private val pairingKeys = PairingKeys.get(identityStore)
    private val pairingStore = PairingStore(DesktopAppStorage.pairingStore())

    private val _uiState = MutableStateFlow(DesktopUiState())
    val uiState: StateFlow<DesktopUiState> = _uiState.asStateFlow()

    @Volatile private var settings: DesktopSettings = settingsRepo.load()
    private var scope: CoroutineScope? = null

    private var mdnsService: WindowsMdnsService? = null
    private var rtspHandler: RtspHandler? = null
    private var timingHandler: TimingHandler? = null
    private var dacpClient: WindowsDacpClient? = null
    private var usbReceiver: QuickTimeUsbReceiver? = null
    @Volatile private var usbStreamActive = false

    private var legacyVideoDecoder: FfmpegVideoDecoder? = null
    private var legacyAudioPlayer: DesktopRaopAudioPlayer? = null
    @Volatile private var legacyAudioSocket: DatagramSocket? = null

    @Volatile private var mirrorServer: MirrorStreamServer? = null
    @Volatile private var audioServer: AudioStreamServer? = null
    @Volatile private var bufferedAudioServer: BufferedAudioServer? = null
    @Volatile private var urlVideoPlayer: WindowsUrlVideoPlayer? = null
    @Volatile private var ntpClient: AirPlayNtpClient? = null
    @Volatile private var eventSocket: ServerSocket? = null
    @Volatile private var eventClientSocket: Socket? = null

    @Volatile private var mirrorAesKey: ByteArray? = null
    @Volatile private var mirrorEcdhSecret: ByteArray? = null
    @Volatile private var mirrorAesIv: ByteArray? = null

    @Volatile private var audioPlaying = false
    @Volatile private var videoPlaying = false
    @Volatile private var npSenderName = "AirPlay"
    @Volatile private var npTitle: String? = null
    @Volatile private var npArtist: String? = null
    @Volatile private var npAlbum: String? = null
    @Volatile private var npArtwork: ByteArray? = null

    fun currentSettings(): DesktopSettings = settings

    @Synchronized
    fun start() {
        if (scope != null) return
        settings = settingsRepo.load()
        StreamStats.overlayEnabled = settings.showDebugOverlay

        val newScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = newScope

        val lanIps = WindowsIdentity.activeLanAddresses().map { it.hostAddress }
        val identity = currentIdentity()
        _uiState.value = DesktopUiState(
            protocolState = ProtocolState.DISABLED,
            registeredName = identity.deviceName,
            lanAddresses = lanIps,
        )

        val (mirrorW, mirrorH) = resolveTargetResolution(settings)
        Logger.i("Starting WindowsAirPlayReceiver name='${identity.deviceName}' res=${mirrorW}x${mirrorH} audio=${settings.audioEnabled} pin=${settings.pinAuthEnabled}")

        newScope.launch {
            try {
                timingHandler = TimingHandler().also { it.start(newScope) }

                mdnsService = WindowsMdnsService(
                    identityProvider = { currentIdentity() },
                    onStateChange = { st ->
                        if (!usbStreamActive) {
                            updateState { copy(protocolState = st, errorMessage = null) }
                        }
                    },
                    onActualNameRegistered = { actual -> updateState { copy(registeredName = actual) } },
                    onNetworkInterfacesChanged = { allIps, usbIps ->
                        updateState { copy(lanAddresses = allIps) }
                        usbReceiver?.updateUsbNetworkIps(usbIps)
                    }
                ).also { it.start(identity.deviceName) }

                usbReceiver = QuickTimeUsbReceiver(
                    frameSink = frameHolder,
                    displayWidth = { mirrorW },
                    displayHeight = { mirrorH },
                    audioEnabledProvider = { settings.audioEnabled },
                    canAutoStartDirectUsb = { !videoPlaying && _uiState.value.protocolState != ProtocolState.CONNECTED },
                    onDirectStreamStarted = { label ->
                        usbStreamActive = true
                        videoPlaying = true
                        updateState {
                            copy(
                                protocolState = ProtocolState.CONNECTED,
                                senderName = label,
                                photo = null,
                                nowPlaying = null,
                                pairingPin = null,
                                hasVideoStream = true,
                                errorMessage = null,
                            )
                        }
                    },
                    onDirectStreamStopped = {
                        if (usbStreamActive) {
                            usbStreamActive = false
                            videoPlaying = false
                            StreamStats.resetStreams()
                            frameHolder.clear()
                            updateState {
                                copy(
                                    protocolState = if (mdnsService != null) ProtocolState.ADVERTISING else ProtocolState.DISABLED,
                                    hasVideoStream = false,
                                    photo = null,
                                    nowPlaying = null,
                                    pairingPin = null,
                                )
                            }
                        }
                    }
                ).also { usb ->
                    usb.updateUsbNetworkIps(WindowsIdentity.activeUsbAddresses().map { ip -> ip.hostAddress })
                    usb.start(newScope)
                    newScope.launch {
                        usb.status.collect { snap ->
                            updateState { copy(usbStatus = snap) }
                        }
                    }
                }

                dacpClient = WindowsDacpClient { mdnsService?.activeJmDnsInstances().orEmpty() }

                rtspHandler = RtspHandler(
                    identityProvider = { currentIdentity() },
                    pairingKeys = pairingKeys,
                    displayWidth = mirrorW,
                    displayHeight = mirrorH,
                    audioEnabled = settings.audioEnabled,
                    onStreamingStarted = { s -> onLegacyStreamingStarted(newScope, s) },
                    onStreamingStopped = { onStreamingStopped() },
                    onPhotoReceived = { bytes, imageType ->
                        updateState {
                            copy(
                                protocolState = ProtocolState.CONNECTED,
                                photo = PhotoFrameData(bytes.copyOf(), imageType),
                                hasVideoStream = false
                            )
                        }
                    },
                    onPhotoCleared = {
                        updateState { copy(photo = null) }
                    },
                    onMirrorSetupKeys = { aesKey, ecdhSecret, aesIv, remoteAddr, senderTimingPort ->
                        startMirrorKeys(newScope, aesKey, ecdhSecret, aesIv, remoteAddr, senderTimingPort)
                    },
                    onMirrorStreamStart = { scid -> startMirrorStream(newScope, scid, mirrorW, mirrorH) },
                    onMirrorAudioStart = { sr, ch, ct, spf -> startMirrorAudio(newScope, sr, ch, ct, spf) },
                    onMirrorAudioStop = { stopMirrorAudio() },
                    onMirrorVideoStop = { stopMirrorVideo() },
                    onBufferedAudioStart = { startBufferedAudio(newScope) },
                    onBufferedAudioStop = { stopBufferedAudio() },
                    onVolume = { v -> audioServer?.setVolume(v) },
                    onNowPlayingMetadata = { title, artist, album ->
                        npTitle = title; npArtist = artist; npAlbum = album
                        emitNowPlaying()
                    },
                    onArtwork = { bytes ->
                        npArtwork = bytes.takeIf { it.isNotEmpty() }
                        emitNowPlaying()
                    },
                    onVideoPlay = { url, start -> startUrlVideo(url, start) },
                    onVideoRate = { rate -> urlVideoPlayer?.setRate(rate) },
                    onVideoScrub = { pos -> urlVideoPlayer?.scrub(pos) },
                    onVideoStop = { stopUrlVideo() },
                    onPlaybackInfo = { urlVideoPlayer?.info() },
                    onRemoteControlInfo = { dacpId, activeRemote -> dacpClient?.configure(dacpId, activeRemote) },
                    pinAuthEnabled = settings.pinAuthEnabled,
                    pairingStore = pairingStore,
                    onShowPin = { pin -> updateState { copy(pairingPin = pin) } }
                ).also { it.start(newScope) }
            } catch (e: Exception) {
                Logger.e("Failed starting WindowsAirPlayReceiver", e)
                updateState { copy(protocolState = ProtocolState.ERROR, errorMessage = e.message ?: "Startup failed") }
            }
        }
    }

    @Synchronized
    fun stop() {
        Logger.i("Stopping WindowsAirPlayReceiver")
        usbStreamActive = false
        runCatching { usbReceiver?.stop() }
        runCatching { rtspHandler?.stop() }
        runCatching { timingHandler?.stop() }
        runCatching { mdnsService?.stop() }
        runCatching { dacpClient?.stop() }
        releaseMediaComponents()
        usbReceiver = null
        rtspHandler = null
        timingHandler = null
        mdnsService = null
        dacpClient = null
        scope?.cancel()
        scope = null
        updateState {
            copy(
                protocolState = ProtocolState.DISABLED,
                photo = null,
                nowPlaying = null,
                pairingPin = null,
                hasVideoStream = false
            )
        }
    }

    fun applySettingsAndRestart(updated: DesktopSettings) {
        settingsRepo.save(updated)
        settings = updated
        StreamStats.overlayEnabled = updated.showDebugOverlay
        stop()
        Thread.sleep(300)
        start()
    }

    fun setDebugOverlay(enabled: Boolean) {
        settings = settings.copy(showDebugOverlay = enabled)
        settingsRepo.save(settings)
        StreamStats.overlayEnabled = enabled
    }

    fun setAlwaysOnTop(enabled: Boolean) {
        settings = settings.copy(alwaysOnTop = enabled)
        settingsRepo.save(settings)
    }

    fun disconnectActiveSession() {
        if (usbStreamActive) {
            usbReceiver?.disconnectDirectSession()
        }
        rtspHandler?.disconnectActiveClient()
    }

    fun connectUsbNow() {
        usbReceiver?.connectDirectNow()
    }

    fun refreshUsbStatus(): UsbStatusSnapshot =
        usbReceiver?.refreshDiagnosticsOnly() ?: _uiState.value.usbStatus

    fun sendRemoteCommand(cmd: String) {
        dacpClient?.sendCommand(cmd)
    }

    fun refreshLanAddresses() {
        updateState { copy(lanAddresses = WindowsIdentity.activeLanAddresses().map { it.hostAddress }) }
    }

    private fun currentIdentity() =
        WindowsIdentity.buildDeviceIdentity(identityStore, settings.effectiveDisplayName)

    private fun resolveTargetResolution(s: DesktopSettings): Pair<Int, Int> {
        val dm = runCatching {
            GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.displayMode
        }.getOrNull()
        val monW = dm?.width ?: 1920
        val monH = dm?.height ?: 1080
        return s.resolutionPreset.resolveDimensions(monW, monH)
    }

    private fun onLegacyStreamingStarted(activeScope: CoroutineScope, session: SessionDescription) {
        activeScope.launch {
            try {
                if (session.hasVideo) {
                    val sps = session.spsBytes
                    val pps = session.ppsBytes
                    if (sps != null && pps != null) {
                        val dec = FfmpegVideoDecoder(frameHolder).also {
                            it.initialize(sps, pps, 1920, 1080)
                        }
                        legacyVideoDecoder = dec
                        rtspHandler?.onVideoNalUnit = { nal, pts -> dec.decodeNalUnit(nal, pts) }
                    }
                }
                if (session.hasAudio) {
                    val player = DesktopRaopAudioPlayer().also {
                        it.initialize(
                            aesKey = session.aesKey.takeIf { session.isAudioEncrypted },
                            aesIv = session.aesIv.takeIf { session.isAudioEncrypted },
                            sampleRate = session.sampleRate,
                            channels = session.channels,
                            codec = session.audioCodec,
                            alacFramesPerPacket = session.alacFramesPerPacket
                        )
                    }
                    legacyAudioPlayer = player
                    startLegacyAudioUdp(activeScope)
                }
                npSenderName = session.senderName.ifBlank { npSenderName }
                videoPlaying = session.hasVideo
                audioPlaying = session.hasAudio
                emitNowPlaying()
                updateState {
                    copy(
                        protocolState = ProtocolState.CONNECTED,
                        senderName = session.senderName.ifBlank { "AirPlay Sender" },
                        photo = null,
                        hasVideoStream = session.hasVideo
                    )
                }
            } catch (e: Exception) {
                Logger.e("Legacy streaming start failed", e)
            }
        }
    }

    private fun startLegacyAudioUdp(activeScope: CoroutineScope) {
        activeScope.launch(Dispatchers.IO) {
            try {
                val sock = DatagramSocket(AUDIO_RTP_PORT)
                legacyAudioSocket = sock
                val buf = ByteArray(16 * 1024)
                val pkt = DatagramPacket(buf, buf.size)
                while (isActive && legacyAudioSocket != null) {
                    sock.receive(pkt)
                    legacyAudioPlayer?.playAudioPacket(pkt.data.copyOf(pkt.length))
                }
            } catch (_: Exception) {
                /* closed on teardown */
            }
        }
    }

    private fun onStreamingStopped() {
        Logger.i("Streaming stopped — returning to ready screen")
        releaseMediaComponents()
        StreamStats.resetStreams()
        frameHolder.clear()
        updateState {
            copy(
                protocolState = ProtocolState.ADVERTISING,
                photo = null,
                nowPlaying = null,
                pairingPin = null,
                hasVideoStream = false
            )
        }
    }

    private fun startMirrorKeys(
        activeScope: CoroutineScope,
        aesKey: ByteArray,
        ecdhSecret: ByteArray,
        aesIv: ByteArray,
        remoteAddr: InetAddress,
        senderTimingPort: Int
    ): Pair<Int, Int> {
        mirrorAesKey = aesKey
        mirrorEcdhSecret = ecdhSecret
        mirrorAesIv = aesIv
        val event = ServerSocket(0)
        eventSocket = event
        activeScope.launch(Dispatchers.IO) {
            try {
                event.accept().use { s ->
                    eventClientSocket = s
                    val buf = ByteArray(4096)
                    val input = s.getInputStream()
                    while (isActive && input.read(buf) != -1) { /* drain */ }
                }
            } catch (_: Exception) {
                /* closed */
            } finally {
                eventClientSocket = null
            }
        }
        val ntp = AirPlayNtpClient(remoteAddr, senderTimingPort).also { ntpClient = it; it.start(activeScope) }
        updateState {
            copy(
                protocolState = ProtocolState.CONNECTED,
                senderName = "AirPlay Device",
                photo = null,
                pairingPin = null
            )
        }
        return event.localPort to ntp.localPort
    }

    private fun startMirrorStream(activeScope: CoroutineScope, scid: Long, w: Int, h: Int): Int {
        val aesKey = mirrorAesKey ?: return 0
        val ecdhSecret = mirrorEcdhSecret ?: return 0
        val server = MirrorStreamServer(
            aesKey = aesKey,
            ecdhSecret = ecdhSecret,
            streamConnectionId = scid,
            surfaceTokenProvider = { Unit },
            decoderFactory = { FfmpegVideoDecoder(frameHolder) },
            width = w,
            height = h
        ).also { mirrorServer = it; it.start(activeScope) }
        videoPlaying = true
        emitNowPlaying()
        updateState { copy(hasVideoStream = true, photo = null) }
        return server.dataPort
    }

    private fun startMirrorAudio(
        activeScope: CoroutineScope,
        sampleRate: Int,
        channels: Int,
        codecType: Int,
        framesPerPacket: Int
    ): Pair<Int, Int> {
        val aesKey = mirrorAesKey ?: return 0 to 0
        val ecdhSecret = mirrorEcdhSecret ?: return 0 to 0
        val aesIv = mirrorAesIv ?: return 0 to 0
        val server = AudioStreamServer(
            aesKey = aesKey,
            ecdhSecret = ecdhSecret,
            aesIv = aesIv,
            sampleRate = sampleRate,
            channels = channels,
            codecType = codecType,
            framesPerPacket = framesPerPacket,
            outputFactory = { DesktopMirrorAudioOutput() }
        ).also { audioServer = it; it.start(activeScope) }
        audioPlaying = true
        emitNowPlaying()
        return server.dataPort to server.controlPort
    }

    private fun stopMirrorAudio() {
        audioServer?.stop()
        audioServer = null
        audioPlaying = false
        clearNowPlayingMetadata()
        emitNowPlaying()
    }

    private fun stopMirrorVideo() {
        mirrorServer?.stop()
        mirrorServer = null
        videoPlaying = false
        frameHolder.clear()
        updateState { copy(hasVideoStream = false) }
        emitNowPlaying()
    }

    private fun startUrlVideo(url: String, startFraction: Double) {
        updateState {
            copy(
                protocolState = ProtocolState.CONNECTED,
                senderName = "AirPlay Video",
                photo = null,
                hasVideoStream = true
            )
        }
        val player = urlVideoPlayer ?: WindowsUrlVideoPlayer(
            frameSink = frameHolder,
            onEnded = { stopUrlVideo() }
        ).also { urlVideoPlayer = it }
        player.play(url, startFraction)
    }

    private fun stopUrlVideo() {
        urlVideoPlayer?.release()
        urlVideoPlayer = null
        onStreamingStopped()
    }

    private fun startBufferedAudio(activeScope: CoroutineScope): Int {
        bufferedAudioServer?.stop()
        val server = BufferedAudioServer().also { bufferedAudioServer = it; it.start(activeScope) }
        audioPlaying = true
        emitNowPlaying()
        return server.dataPort
    }

    private fun stopBufferedAudio() {
        bufferedAudioServer?.stop()
        bufferedAudioServer = null
        audioPlaying = false
        clearNowPlayingMetadata()
        emitNowPlaying()
    }

    private fun releaseMediaComponents() {
        rtspHandler?.onVideoNalUnit = null
        runCatching { legacyAudioSocket?.close() }
        legacyAudioSocket = null
        runCatching { mirrorServer?.stop() }; mirrorServer = null
        runCatching { audioServer?.stop() }; audioServer = null
        runCatching { bufferedAudioServer?.stop() }; bufferedAudioServer = null
        runCatching { urlVideoPlayer?.release() }; urlVideoPlayer = null
        runCatching { ntpClient?.stop() }; ntpClient = null
        runCatching { eventClientSocket?.close() }; eventClientSocket = null
        runCatching { eventSocket?.close() }; eventSocket = null
        mirrorAesKey = null
        mirrorEcdhSecret = null
        mirrorAesIv = null
        runCatching { legacyVideoDecoder?.release() }; legacyVideoDecoder = null
        runCatching { legacyAudioPlayer?.release() }; legacyAudioPlayer = null
        audioPlaying = false
        videoPlaying = false
        clearNowPlayingMetadata()
    }

    private fun emitNowPlaying() {
        val show = audioPlaying && !videoPlaying
        val np = if (show) NowPlayingInfo(npSenderName, npTitle, npArtist, npAlbum, npArtwork) else null
        updateState { copy(nowPlaying = np) }
    }

    private fun clearNowPlayingMetadata() {
        npTitle = null; npArtist = null; npAlbum = null; npArtwork = null
    }

    private inline fun updateState(transform: DesktopUiState.() -> DesktopUiState) {
        _uiState.value = _uiState.value.transform()
    }

    companion object {
        private const val AUDIO_RTP_PORT = 6001
    }
}
