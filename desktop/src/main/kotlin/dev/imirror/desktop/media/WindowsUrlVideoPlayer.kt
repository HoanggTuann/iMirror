package dev.imirror.desktop.media

import dev.imirror.receiver.airplay.H264SpsParser
import dev.imirror.receiver.airplay.PlaybackInfo
import dev.imirror.receiver.airplay.StreamStats
import dev.imirror.receiver.util.Logger
import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avutil.AVChannelLayout
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avcodec.*
import org.bytedeco.ffmpeg.global.avformat.*
import org.bytedeco.ffmpeg.global.avutil.*
import org.bytedeco.ffmpeg.global.swresample.*
import org.bytedeco.ffmpeg.global.swscale.*
import org.bytedeco.ffmpeg.swresample.SwrContext
import org.bytedeco.ffmpeg.swscale.SwsContext
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.DoublePointer
import org.bytedeco.javacpp.IntPointer
import org.bytedeco.javacpp.PointerPointer

/**
 * AirPlay URL video player (`POST /play` from Safari / Photos / third-party apps) for Windows.
 * Uses FFmpeg `libavformat` + `libavcodec` to fetch and play HTTP/HTTPS/HLS streams.
 */
class WindowsUrlVideoPlayer(
    private val frameSink: VideoFrameSink,
    private val onEnded: () -> Unit = {},
) {
    @Volatile private var running = false
    @Volatile private var paused = false
    @Volatile private var ready = false
    @Volatile private var durationSec = 0.0
    @Volatile private var positionSec = 0.0
    @Volatile private var pendingSeekSec: Double? = null
    private var worker: Thread? = null

    @Synchronized
    fun play(url: String, startFraction: Double) {
        release()
        running = true
        paused = false
        ready = false
        durationSec = 0.0
        positionSec = 0.0
        pendingSeekSec = null
        worker = Thread({ runPlayer(url, startFraction.coerceIn(0.0, 1.0)) }, "iMirror-UrlVideo").apply {
            isDaemon = true
            start()
        }
    }

    fun setRate(rate: Float) {
        paused = rate <= 0f
    }

    fun scrub(posSec: Double) {
        pendingSeekSec = posSec.coerceAtLeast(0.0)
    }

    fun info(): PlaybackInfo? {
        if (!running && !ready) return null
        if (!ready) return PlaybackInfo(0.0, 0.0, 0.0, readyToPlay = false)
        return PlaybackInfo(
            durationSec = durationSec,
            positionSec = positionSec,
            rate = if (paused) 0.0 else 1.0,
            readyToPlay = true
        )
    }

    @Synchronized
    fun release() {
        running = false
        val t = worker
        worker = null
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(1500) }
        }
        ready = false
    }

    private fun runPlayer(url: String, startFraction: Double) {
        avformat_network_init()
        val fmtCtx = avformat_alloc_context()
        var videoCtx: AVCodecContext? = null
        var audioCtx: AVCodecContext? = null
        var pcmSink: WindowsPcmSink? = null
        var sws: SwsContext? = null
        var swr: SwrContext? = null
        var outLayout: AVChannelLayout? = null
        var bgraBuf: BytePointer? = null
        var bgraCap = 0
        var audioScratch = BytePointer(32768L)
        var audioScratchCap = 32768
        val pkt = av_packet_alloc()
        val frame = av_frame_alloc()

        try {
            if (avformat_open_input(fmtCtx, url, null, null) < 0) {
                Logger.e("URL video: failed to open $url")
                onEnded()
                return
            }
            if (avformat_find_stream_info(fmtCtx, null as AVDictionary?) < 0) {
                Logger.e("URL video: failed reading stream info")
                onEnded()
                return
            }

            if (fmtCtx.duration() > 0) {
                durationSec = fmtCtx.duration().toDouble() / AV_TIME_BASE
            }

            var videoIdx = -1
            var audioIdx = -1
            for (i in 0 until fmtCtx.nb_streams()) {
                val st = fmtCtx.streams(i)
                val par = st.codecpar()
                if (videoIdx < 0 && par.codec_type() == AVMEDIA_TYPE_VIDEO) videoIdx = i
                else if (audioIdx < 0 && par.codec_type() == AVMEDIA_TYPE_AUDIO) audioIdx = i
            }

            if (videoIdx >= 0) {
                val par = fmtCtx.streams(videoIdx).codecpar()
                val dec = avcodec_find_decoder(par.codec_id())
                if (dec != null) {
                    videoCtx = avcodec_alloc_context3(dec).also {
                        avcodec_parameters_to_context(it, par)
                        it.thread_count(4)
                        avcodec_open2(it, dec, null as AVDictionary?)
                    }
                }
            }

            var outChannels = 2
            var outSampleRate = 44100
            if (audioIdx >= 0) {
                val par = fmtCtx.streams(audioIdx).codecpar()
                val dec = avcodec_find_decoder(par.codec_id())
                if (dec != null) {
                    audioCtx = avcodec_alloc_context3(dec).also {
                        avcodec_parameters_to_context(it, par)
                        avcodec_open2(it, dec, null as AVDictionary?)
                    }
                    outChannels = par.ch_layout().nb_channels().coerceIn(1, 2)
                    outSampleRate = par.sample_rate().takeIf { it > 0 } ?: 44100
                    pcmSink = WindowsPcmSink(outSampleRate, outChannels, bufferMs = 150)
                }
            }

            if (startFraction > 0.0 && durationSec > 0.0) {
                val seekUs = (startFraction * durationSec * AV_TIME_BASE).toLong()
                av_seek_frame(fmtCtx, -1, seekUs, AVSEEK_FLAG_BACKWARD)
            }

            ready = true
            var lastVideoW = 0
            var lastVideoH = 0
            var lastVideoFmt = -1
            var lastAudioSr = -1
            var lastAudioFmt = -1
            var lastAudioCh = -1
            var baseWallMs = System.currentTimeMillis()
            var baseMediaMs = 0L
            var hasClock = false

            while (running) {
                if (paused) {
                    hasClock = false
                    Thread.sleep(40)
                    continue
                }

                val seekReq = pendingSeekSec
                if (seekReq != null) {
                    pendingSeekSec = null
                    val targetUs = (seekReq * AV_TIME_BASE).toLong()
                    av_seek_frame(fmtCtx, -1, targetUs, AVSEEK_FLAG_BACKWARD)
                    videoCtx?.let { avcodec_flush_buffers(it) }
                    audioCtx?.let { avcodec_flush_buffers(it) }
                    pcmSink?.flush()
                    positionSec = seekReq
                    hasClock = false
                }

                val readRc = av_read_frame(fmtCtx, pkt)
                if (readRc < 0) break

                val idx = pkt.stream_index()
                if (idx == videoIdx && videoCtx != null) {
                    val timeBase = fmtCtx.streams(videoIdx).time_base()
                    if (avcodec_send_packet(videoCtx, pkt) >= 0) {
                        while (running && avcodec_receive_frame(videoCtx, frame) >= 0) {
                            val pts = frame.best_effort_timestamp()
                            if (pts != AV_NOPTS_VALUE) {
                                val mediaMs = (pts * 1000L * timeBase.num()) / timeBase.den().coerceAtLeast(1)
                                positionSec = mediaMs / 1000.0
                                if (!hasClock) {
                                    baseWallMs = System.currentTimeMillis()
                                    baseMediaMs = mediaMs
                                    hasClock = true
                                } else {
                                    val expectedWall = baseWallMs + (mediaMs - baseMediaMs)
                                    val waitMs = expectedWall - System.currentTimeMillis()
                                    if (waitMs in 2..250) Thread.sleep(waitMs)
                                }
                            }

                            val w = frame.width()
                            val h = frame.height()
                            val fmt = frame.format()
                            if (H264SpsParser.isPlausibleSize(w, h)) {
                                if (w != StreamStats.videoWidth || h != StreamStats.videoHeight) {
                                    StreamStats.videoWidth = w
                                    StreamStats.videoHeight = h
                                    StreamStats.videoRes = "${w}x${h}"
                                }
                                if (sws == null || w != lastVideoW || h != lastVideoH || fmt != lastVideoFmt) {
                                    sws = sws_getCachedContext(
                                        sws, w, h, fmt, w, h, AV_PIX_FMT_BGRA,
                                        SWS_BILINEAR, null, null, null as DoublePointer?
                                    )
                                    lastVideoW = w; lastVideoH = h; lastVideoFmt = fmt
                                }
                                val needed = w * h * 4
                                if (bgraBuf == null || bgraCap < needed) {
                                    bgraBuf?.close()
                                    bgraCap = needed
                                    bgraBuf = BytePointer(needed.toLong())
                                }
                                val outPtr = bgraBuf
                                val swsCtx = sws
                                if (swsCtx != null) {
                                    val dstData = PointerPointer<BytePointer>(1L).put(0L, outPtr)
                                    val dstLines = IntPointer(1L).put(0L, w * 4)
                                    sws_scale(swsCtx, frame.data(), frame.linesize(), 0, h, dstData, dstLines)
                                    dstData.close()
                                    dstLines.close()
                                    frameSink.submitFrame(w, h, outPtr, needed)
                                }
                            }
                            av_frame_unref(frame)
                        }
                    }
                } else if (idx == audioIdx && audioCtx != null && pcmSink != null) {
                    if (avcodec_send_packet(audioCtx, pkt) >= 0) {
                        while (running && avcodec_receive_frame(audioCtx, frame) >= 0) {
                            val inSr = frame.sample_rate().takeIf { it > 0 } ?: outSampleRate
                            val inFmt = frame.format()
                            val inCh = frame.ch_layout().nb_channels().takeIf { it > 0 } ?: outChannels
                            if (swr == null || inSr != lastAudioSr || inFmt != lastAudioFmt || inCh != lastAudioCh) {
                                swr?.let { swr_free(it) }
                                outLayout?.let { av_channel_layout_uninit(it); it.close() }
                                val l = AVChannelLayout()
                                av_channel_layout_default(l, outChannels)
                                val newSwr = SwrContext()
                                if (swr_alloc_set_opts2(
                                        newSwr, l, AV_SAMPLE_FMT_S16, outSampleRate,
                                        frame.ch_layout(), inFmt, inSr, 0, null
                                    ) >= 0 && swr_init(newSwr) >= 0
                                ) {
                                    swr = newSwr
                                    outLayout = l
                                    lastAudioSr = inSr; lastAudioFmt = inFmt; lastAudioCh = inCh
                                } else {
                                    swr_free(newSwr); av_channel_layout_uninit(l); l.close()
                                }
                            }
                            val s = swr
                            if (s != null) {
                                val maxSamples = swr_get_out_samples(s, frame.nb_samples()) + 64
                                val bytesNeeded = maxSamples * outChannels * 2
                                if (bytesNeeded > audioScratchCap) {
                                    audioScratch.close()
                                    audioScratchCap = bytesNeeded * 2
                                    audioScratch = BytePointer(audioScratchCap.toLong())
                                }
                                val outPtrs = PointerPointer<BytePointer>(1L).put(0L, audioScratch)
                                val nSamples = swr_convert(s, outPtrs, maxSamples, frame.extended_data(), frame.nb_samples())
                                outPtrs.close()
                                if (nSamples > 0) {
                                    val nBytes = nSamples * outChannels * 2
                                    val pcm = ByteArray(nBytes)
                                    audioScratch.get(pcm, 0, nBytes)
                                    pcmSink.writePcm(pcm, nBytes)
                                }
                            }
                            av_frame_unref(frame)
                        }
                    }
                }
                av_packet_unref(pkt)
            }

            if (running) {
                Logger.i("URL video completed")
                onEnded()
            }
        } catch (e: Exception) {
            if (running) Logger.e("URL video playback error", e)
        } finally {
            runCatching { av_frame_free(frame) }
            runCatching { av_packet_free(pkt) }
            runCatching { sws?.let { sws_freeContext(it) } }
            runCatching { swr?.let { swr_free(it) } }
            runCatching { outLayout?.let { av_channel_layout_uninit(it); it.close() } }
            runCatching { bgraBuf?.close() }
            runCatching { audioScratch.close() }
            runCatching { pcmSink?.close() }
            runCatching { videoCtx?.let { avcodec_free_context(it) } }
            runCatching { audioCtx?.let { avcodec_free_context(it) } }
            runCatching { avformat_close_input(fmtCtx) }
        }
    }
}
