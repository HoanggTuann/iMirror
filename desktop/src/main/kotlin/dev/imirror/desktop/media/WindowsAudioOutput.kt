package dev.imirror.desktop.media

import dev.imirror.receiver.airplay.RaopAudioDecoder
import dev.imirror.receiver.airplay.AudioCodec
import dev.imirror.receiver.airplay.handshake.AlacDecoder
import dev.imirror.receiver.airplay.handshake.AudioStreamServer
import dev.imirror.receiver.airplay.handshake.MirrorAudioOutput
import dev.imirror.receiver.util.Logger
import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avutil.AVChannelLayout
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avcodec.*
import org.bytedeco.ffmpeg.global.avutil.*
import org.bytedeco.ffmpeg.global.swresample.*
import org.bytedeco.ffmpeg.swresample.SwrContext
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.PointerPointer
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.SourceDataLine

/**
 * Low-latency Windows PCM audio output via JavaSound [SourceDataLine] (16-bit signed LE PCM).
 */
class WindowsPcmSink(
    private val sampleRate: Int,
    private val channels: Int,
    bufferMs: Int = 65
) {
    private var line: SourceDataLine? = null
    @Volatile private var gain: Float = 1f

    init {
        val format = AudioFormat(
            AudioFormat.Encoding.PCM_SIGNED,
            sampleRate.toFloat(),
            16,
            channels,
            channels * 2,
            sampleRate.toFloat(),
            false
        )
        val info = DataLine.Info(SourceDataLine::class.java, format)
        val bytesPerFrame = channels * 2
        val desiredBytes = ((sampleRate * bufferMs / 1000) * bytesPerFrame).coerceAtLeast(bytesPerFrame * 512)
        runCatching {
            val dataLine = AudioSystem.getLine(info) as SourceDataLine
            dataLine.open(format, desiredBytes)
            dataLine.start()
            line = dataLine
            Logger.i("Windows Audio opened: ${sampleRate}Hz ${channels}ch buf=${dataLine.bufferSize}B")
        }.onFailure { e ->
            Logger.e("Failed opening Windows audio device (${sampleRate}Hz x$channels)", e)
        }
    }

    fun setVolumeGain(newGain: Float) {
        gain = newGain.coerceIn(0f, 1f)
    }

    fun writePcm(pcm: ByteArray, length: Int = pcm.size) {
        val outLine = line ?: return
        if (length <= 0) return
        val g = gain
        if (g <= 0.0001f) {
            val silence = ByteArray(length)
            outLine.write(silence, 0, length)
            return
        }
        if (g >= 0.999f) {
            outLine.write(pcm, 0, length)
            return
        }
        val scaled = ByteArray(length)
        var i = 0
        while (i + 1 < length) {
            val sample = ((pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)).toShort()
            val v = (sample * g).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            scaled[i] = (v and 0xFF).toByte()
            scaled[i + 1] = ((v ushr 8) and 0xFF).toByte()
            i += 2
        }
        outLine.write(scaled, 0, length)
    }

    fun flush() {
        runCatching { line?.flush() }
    }

    fun close() {
        runCatching { line?.stop() }
        runCatching { line?.flush() }
        runCatching { line?.close() }
        line = null
    }
}

/**
 * FFmpeg-backed audio decoder for AirPlay frames (AAC-ELD, AAC-LC, or ALAC) outputting 16-bit PCM.
 */
class FfmpegAudioCodecDecoder(
    private val codecId: Int,
    private val extradata: ByteArray?,
    private val outSampleRate: Int,
    private val outChannels: Int,
) {
    private var ctx: AVCodecContext? = null
    private var pkt: AVPacket? = null
    private var frame: AVFrame? = null
    private var swr: SwrContext? = null
    private var outLayout: AVChannelLayout? = null
    private var lastInSampleRate = -1
    private var lastInFormat = -1
    private var lastInChannels = -1
    private var scratchBuf = BytePointer(32768L)
    private var scratchCap = 32768

    init {
        val codec = avcodec_find_decoder(codecId)
            ?: error("FFmpeg decoder missing for codecId=$codecId")
        val c = avcodec_alloc_context3(codec)
            ?: error("avcodec_alloc_context3 failed")
        c.sample_rate(outSampleRate)
        val initLayout = AVChannelLayout()
        av_channel_layout_default(initLayout, outChannels)
        c.ch_layout(initLayout)
        av_channel_layout_uninit(initLayout)
        initLayout.close()

        if (extradata != null && extradata.isNotEmpty()) {
            val extraPtr = BytePointer(av_mallocz((extradata.size + AV_INPUT_BUFFER_PADDING_SIZE).toLong()))
            extraPtr.put(extradata, 0, extradata.size)
            c.extradata(extraPtr)
            c.extradata_size(extradata.size)
        }

        val rc = avcodec_open2(c, codec, null as AVDictionary?)
        if (rc < 0) {
            avcodec_free_context(c)
            error("avcodec_open2 failed for codecId=$codecId (rc=$rc)")
        }
        ctx = c
        pkt = av_packet_alloc()
        frame = av_frame_alloc()
    }

    fun decode(encoded: ByteArray): ByteArray? {
        val c = ctx ?: return null
        val p = pkt ?: return null
        val f = frame ?: return null

        if (av_new_packet(p, encoded.size) < 0) return null
        p.data().put(encoded, 0, encoded.size)
        val sendRc = avcodec_send_packet(c, p)
        av_packet_unref(p)
        if (sendRc < 0) return null

        var pcmOut: ByteArray? = null
        while (avcodec_receive_frame(c, f) >= 0) {
            val chunk = resampleFrame(f)
            av_frame_unref(f)
            if (chunk != null) {
                pcmOut = if (pcmOut == null) chunk else pcmOut + chunk
            }
        }
        return pcmOut
    }

    private fun resampleFrame(f: AVFrame): ByteArray? {
        val inSr = f.sample_rate().takeIf { it > 0 } ?: outSampleRate
        val inFmt = f.format()
        val inCh = f.ch_layout().nb_channels().takeIf { it > 0 } ?: outChannels
        if (swr == null || inSr != lastInSampleRate || inFmt != lastInFormat || inCh != lastInChannels) {
            swr?.let { swr_free(it) }
            outLayout?.let {
                av_channel_layout_uninit(it)
                it.close()
            }
            val layout = AVChannelLayout()
            av_channel_layout_default(layout, outChannels)
            val newSwr = SwrContext()
            val allocRc = swr_alloc_set_opts2(
                newSwr,
                layout,
                AV_SAMPLE_FMT_S16,
                outSampleRate,
                f.ch_layout(),
                inFmt,
                inSr,
                0,
                null
            )
            if (allocRc < 0 || swr_init(newSwr) < 0) {
                swr_free(newSwr)
                av_channel_layout_uninit(layout)
                layout.close()
                return null
            }
            swr = newSwr
            outLayout = layout
            lastInSampleRate = inSr
            lastInFormat = inFmt
            lastInChannels = inCh
        }

        val s = swr ?: return null
        val maxOutSamples = swr_get_out_samples(s, f.nb_samples()) + 64
        val neededBytes = maxOutSamples * outChannels * 2
        if (neededBytes > scratchCap) {
            scratchBuf.close()
            scratchCap = neededBytes * 2
            scratchBuf = BytePointer(scratchCap.toLong())
        }
        val outPtrs = PointerPointer<BytePointer>(1L).put(0L, scratchBuf)
        val convertedSamples = swr_convert(s, outPtrs, maxOutSamples, f.extended_data(), f.nb_samples())
        outPtrs.close()
        if (convertedSamples <= 0) return null

        val totalBytes = convertedSamples * outChannels * 2
        val result = ByteArray(totalBytes)
        scratchBuf.get(result, 0, totalBytes)
        return result
    }

    fun close() {
        runCatching { swr?.let { swr_free(it) } }
        runCatching {
            outLayout?.let {
                av_channel_layout_uninit(it)
                it.close()
            }
        }
        runCatching { frame?.let { av_frame_free(it) } }
        runCatching { pkt?.let { av_packet_free(it) } }
        runCatching { ctx?.let { avcodec_free_context(it) } }
        runCatching { scratchBuf.close() }
        swr = null
        outLayout = null
        frame = null
        pkt = null
        ctx = null
    }
}

/**
 * Windows AirPlay mirroring audio decoder + player (supports AAC-ELD ct=8, AAC-LC ct=4, ALAC ct=2).
 */
class DesktopMirrorAudioOutput : MirrorAudioOutput {
    private var pcmSink: WindowsPcmSink? = null
    private var alac: AlacDecoder? = null
    private var ffmpegAudio: FfmpegAudioCodecDecoder? = null
    private var firstPcm = true
    @Volatile private var volumeGain = 1f

    override fun initialize(codecType: Int, sampleRate: Int, channels: Int, framesPerPacket: Int) {
        pcmSink = WindowsPcmSink(sampleRate, channels).also { it.setVolumeGain(volumeGain) }
        when (codecType) {
            AudioStreamServer.CT_ALAC -> {
                alac = runCatching {
                    AlacDecoder(sampleRate, channels, framesPerPacket)
                }.onFailure { e ->
                    Logger.w("Native ALAC DLL init failed (${e.message}), using FFmpeg ALAC decoder")
                }.getOrNull()
                if (alac == null) {
                    val cookie = buildAlacMp4Extradata(sampleRate, channels, framesPerPacket)
                    ffmpegAudio = FfmpegAudioCodecDecoder(AV_CODEC_ID_ALAC, cookie, sampleRate, channels)
                }
                Logger.i("Desktop audio decoder: ALAC ${sampleRate}Hz x$channels spf=$framesPerPacket")
            }
            AudioStreamServer.CT_AAC_LC -> {
                val asc = AudioStreamServer.buildAacLcAsc(sampleRate, channels)
                ffmpegAudio = FfmpegAudioCodecDecoder(AV_CODEC_ID_AAC, asc, sampleRate, channels)
                Logger.i("Desktop audio decoder: AAC-LC ${sampleRate}Hz x$channels")
            }
            else -> {
                val asc = AudioStreamServer.buildAacEldAsc(sampleRate, channels)
                ffmpegAudio = FfmpegAudioCodecDecoder(AV_CODEC_ID_AAC, asc, sampleRate, channels)
                Logger.i("Desktop audio decoder: AAC-ELD ${sampleRate}Hz x$channels (ct=$codecType)")
            }
        }
    }

    override fun decodeAndPlay(decryptedFrame: ByteArray) {
        val pcm = alac?.decode(decryptedFrame) ?: ffmpegAudio?.decode(decryptedFrame) ?: return
        if (firstPcm) {
            Logger.i("Audio: first decoded PCM (${pcm.size}B) -> Windows audio out")
            firstPcm = false
        }
        pcmSink?.writePcm(pcm)
    }

    override fun setVolume(volumeGain: Float) {
        this.volumeGain = volumeGain
        pcmSink?.setVolumeGain(volumeGain)
    }

    override fun release() {
        runCatching { alac?.close() }
        runCatching { ffmpegAudio?.close() }
        runCatching { pcmSink?.close() }
        alac = null
        ffmpegAudio = null
        pcmSink = null
    }
}

/**
 * Legacy RAOP UDP audio player for Windows (used for Apple Music / iTunes RAOP sessions).
 */
class DesktopRaopAudioPlayer {
    private val decoder = RaopAudioDecoder()
    private var pcmSink: WindowsPcmSink? = null
    private var ffmpegFallback: FfmpegAudioCodecDecoder? = null

    fun initialize(
        aesKey: ByteArray?,
        aesIv: ByteArray?,
        sampleRate: Int,
        channels: Int,
        codec: AudioCodec,
        alacFramesPerPacket: Int,
    ) {
        pcmSink = WindowsPcmSink(sampleRate, channels)
        decoder.validateAndInit(
            aesKey = aesKey,
            aesIv = aesIv,
            sampleRate = sampleRate,
            channels = channels,
            codec = codec,
            alacFramesPerPacket = alacFramesPerPacket,
            alacFallbackFactory = {
                val cookie = buildAlacMp4Extradata(sampleRate, channels, alacFramesPerPacket)
                val dec = FfmpegAudioCodecDecoder(AV_CODEC_ID_ALAC, cookie, sampleRate, channels)
                ffmpegFallback = dec
                { bytes -> dec.decode(bytes) }
            }
        )
    }

    fun playAudioPacket(rtpPacket: ByteArray) {
        val pcm = decoder.decodeRtpPacket(rtpPacket) ?: return
        pcmSink?.writePcm(pcm)
    }

    fun release() {
        decoder.release()
        runCatching { ffmpegFallback?.close() }
        runCatching { pcmSink?.close() }
        ffmpegFallback = null
        pcmSink = null
    }
}

/**
 * Builds the 36-byte MP4 `alac` atom extradata expected by FFmpeg's `alac` decoder:
 * 4B size (36), 4B `"alac"`, 4B version/flags (0), followed by 24B `ALACSpecificConfig`.
 */
fun buildAlacMp4Extradata(sampleRate: Int, channels: Int, frameLength: Int): ByteArray {
    val magic = AlacDecoder.buildMagicCookie(sampleRate, channels, frameLength)
    return byteArrayOf(
        0x00, 0x00, 0x00, 0x24,
        'a'.code.toByte(), 'l'.code.toByte(), 'a'.code.toByte(), 'c'.code.toByte(),
        0x00, 0x00, 0x00, 0x00
    ) + magic
}
