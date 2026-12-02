package dev.imirror.desktop.usb

import dev.imirror.receiver.airplay.StreamStats
import dev.imirror.receiver.util.Logger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

fun interface UsbPacketSink {
    fun sendPacket(frameWithLengthPrefix: ByteArray)
}

interface UsbMediaConsumer {
    fun onVideoConfig(spsAnnexB: ByteArray, ppsAnnexB: ByteArray, width: Int, height: Int, codec: Int)
    fun onVideoNalUnit(nalAnnexB: ByteArray, ptsUs: Long)
    fun onAudioConfig(asbd: AudioStreamBasicDescription)
    fun onAudioPcm(pcmBytes: ByteArray)
}

/**
 * Pure-Kotlin state machine for QuickTime wired USB mirroring sessions.
 * Handles PING/SYNC/ASYN handshakes, clock/skew synchronization, video H.264 NALUs (`FEED`),
 * audio LPCM buffers (`EAT!`), and clean teardown (`HPA0` / `HPD0` + `RELS`).
 */
class QuickTimeMessageProcessor(
    private val packetSink: UsbPacketSink,
    private val mediaConsumer: UsbMediaConsumer,
    private val displayWidth: Int = 1920,
    private val displayHeight: Int = 1200,
    private val audioEnabled: Boolean = true,
    private val clockFactory: (Long) -> CMClock = { id -> CMClock(id) },
) {
    private var mainClock: CMClock = clockFactory(1L)
    private var localAudioClock: CMClock = clockFactory(1L)
    private var deviceAudioClockRef: Long = 0L
    private var needMessage: ByteArray? = null

    private var firstAudioTimeTaken = false
    private lateinit var startDeviceAudioTime: CMTime
    private lateinit var startLocalAudioTime: CMTime
    private lateinit var lastDeviceAudioTime: CMTime
    private lateinit var lastLocalAudioTime: CMTime

    private val releaseRemaining = AtomicInteger(2)
    private val releaseLatch = CountDownLatch(1)

    private var lastReportedW = 0
    private var lastReportedH = 0
    private var fpsWindowStartNs = System.nanoTime()
    private var fpsWindowFrames = 0

    fun receivePayload(payload: ByteArray) {
        val pkt = try {
            QuickTimePackets.parsePayload(payload)
        } catch (e: Exception) {
            Logger.w("Ignoring malformed QuickTime USB packet (len=${payload.size}): ${e.message}")
            return
        }

        when (pkt) {
            is QuickTimePacket.Ping -> {
                Logger.d("USB QuickTime PING received")
                packetSink.sendPacket(QuickTimePackets.buildPingFrame())
            }
            is QuickTimePacket.SyncOg -> {
                packetSink.sendPacket(QuickTimePackets.buildOgReplyFrame(pkt.correlationId))
            }
            is QuickTimePacket.SyncCwpa -> {
                val clockRef = pkt.deviceClockRef + 1000L
                localAudioClock = clockFactory(clockRef)
                deviceAudioClockRef = pkt.deviceClockRef

                val w = displayWidth.coerceAtLeast(1920).toDouble()
                val h = displayHeight.coerceAtLeast(1200).toDouble()
                val hpd1 = QuickTimePackets.buildHpd1Frame(w, h)
                packetSink.sendPacket(hpd1)
                packetSink.sendPacket(hpd1)
                packetSink.sendPacket(QuickTimePackets.buildClockRefReplyFrame(pkt.correlationId, clockRef))
                if (audioEnabled) {
                    packetSink.sendPacket(QuickTimePackets.buildHpa1Frame(pkt.deviceClockRef))
                }
            }
            is QuickTimePacket.SyncCvrp -> {
                val need = QuickTimePackets.buildNeedFrame(pkt.deviceClockRef)
                needMessage = need
                packetSink.sendPacket(need)
                val hostClockRef = pkt.deviceClockRef + 0x1000AFL
                packetSink.sendPacket(QuickTimePackets.buildClockRefReplyFrame(pkt.correlationId, hostClockRef))
            }
            is QuickTimePacket.SyncClok -> {
                val clockRef = pkt.clockRef + 0x10000L
                mainClock = clockFactory(clockRef)
                packetSink.sendPacket(QuickTimePackets.buildClockRefReplyFrame(pkt.correlationId, clockRef))
            }
            is QuickTimePacket.SyncTime -> {
                packetSink.sendPacket(QuickTimePackets.buildTimeReplyFrame(pkt.correlationId, mainClock.getTime()))
            }
            is QuickTimePacket.SyncAfmt -> {
                mediaConsumer.onAudioConfig(pkt.asbd)
                packetSink.sendPacket(QuickTimePackets.buildAfmtReplyFrame(pkt.correlationId))
            }
            is QuickTimePacket.SyncSkew -> {
                val skew = if (firstAudioTimeTaken) {
                    CMClock.calculateSkew(
                        startLocalAudioTime,
                        lastLocalAudioTime,
                        startDeviceAudioTime,
                        lastDeviceAudioTime,
                    )
                } else {
                    48000.0
                }
                packetSink.sendPacket(QuickTimePackets.buildSkewReplyFrame(pkt.correlationId, skew))
            }
            is QuickTimePacket.SyncStop -> {
                packetSink.sendPacket(QuickTimePackets.buildStopReplyFrame(pkt.correlationId))
            }
            is QuickTimePacket.AsynSampleBuf -> {
                if (pkt.subtype == QuickTimePacketMagic.EAT) {
                    handleAudioSample(pkt.sampleBuffer)
                } else {
                    handleVideoSample(pkt.sampleBuffer)
                }
            }
            is QuickTimePacket.AsynRels -> {
                if (releaseRemaining.decrementAndGet() <= 0) {
                    releaseLatch.countDown()
                }
            }
            is QuickTimePacket.AsynInfo -> {
                // Informational metadata (SPRP/SRAT/TBAS/TJMP)
            }
            is QuickTimePacket.Unknown -> {
                Logger.d("Ignoring unknown USB packet magic=0x${pkt.magic.toUInt().toString(16)} sub=0x${pkt.subtype.toUInt().toString(16)}")
            }
        }
    }

    private fun handleAudioSample(buf: CMSampleBuffer) {
        val pts = buf.outputPresentationTimestamp
        if (!firstAudioTimeTaken) {
            startDeviceAudioTime = pts
            startLocalAudioTime = localAudioClock.getTime()
            lastDeviceAudioTime = pts
            lastLocalAudioTime = startLocalAudioTime
            firstAudioTimeTaken = true
        } else {
            lastDeviceAudioTime = pts
            lastLocalAudioTime = localAudioClock.getTime()
        }
        buf.formatDescription?.asbd?.let { asbd ->
            mediaConsumer.onAudioConfig(asbd)
        }
        val pcm = buf.sampleData ?: return
        if (pcm.isNotEmpty()) {
            StreamStats.audioActive = true
            mediaConsumer.onAudioPcm(pcm)
        }
    }

    private fun handleVideoSample(buf: CMSampleBuffer) {
        buf.formatDescription?.let { fd ->
            val sps = fd.spsAnnexB()
            val pps = fd.ppsAnnexB()
            if (fd.width > 0 && fd.height > 0 && (fd.width != lastReportedW || fd.height != lastReportedH)) {
                lastReportedW = fd.width
                lastReportedH = fd.height
                StreamStats.videoWidth = fd.width
                StreamStats.videoHeight = fd.height
                StreamStats.videoRes = "${fd.width}x${fd.height}"
            }
            if (sps.isNotEmpty() || pps.isNotEmpty()) {
                mediaConsumer.onVideoConfig(sps, pps, fd.width, fd.height, fd.codec)
            }
        }

        val ptsUs = buf.outputPresentationTimestamp.toPresentationTimeUs()
        val nalus = buf.extractAnnexBNalUnits()
        if (nalus.isNotEmpty()) {
            for (nalu in nalus) {
                mediaConsumer.onVideoNalUnit(nalu, ptsUs)
            }
            fpsWindowFrames++
            val nowNs = System.nanoTime()
            val elapsedNs = nowNs - fpsWindowStartNs
            if (elapsedNs >= 1_000_000_000L) {
                StreamStats.videoFps = ((fpsWindowFrames * 1_000_000_000L) / elapsedNs).toInt()
                fpsWindowFrames = 0
                fpsWindowStartNs = nowNs
            }
        }

        needMessage?.let { packetSink.sendPacket(it) }
    }

    fun closeSession(waitForReleaseMs: Long = 1500L) {
        runCatching {
            if (audioEnabled && deviceAudioClockRef != 0L) {
                packetSink.sendPacket(QuickTimePackets.buildHpa0Frame(deviceAudioClockRef))
            }
            packetSink.sendPacket(QuickTimePackets.buildHpd0Frame())
            releaseLatch.await(waitForReleaseMs, TimeUnit.MILLISECONDS)
            packetSink.sendPacket(QuickTimePackets.buildHpd0Frame())
        }
    }
}
