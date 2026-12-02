package dev.imirror.desktop.media

import dev.imirror.receiver.airplay.H264SpsParser
import dev.imirror.receiver.airplay.StreamStats
import dev.imirror.receiver.airplay.handshake.MirrorVideoDecoder
import dev.imirror.receiver.util.Logger
import org.bytedeco.ffmpeg.avcodec.AVCodecContext
import org.bytedeco.ffmpeg.avcodec.AVPacket
import org.bytedeco.ffmpeg.avutil.AVDictionary
import org.bytedeco.ffmpeg.avutil.AVFrame
import org.bytedeco.ffmpeg.global.avcodec.*
import org.bytedeco.ffmpeg.global.avutil.*
import org.bytedeco.ffmpeg.global.swscale.*
import org.bytedeco.ffmpeg.swscale.SwsContext
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.DoublePointer
import org.bytedeco.javacpp.IntPointer
import org.bytedeco.javacpp.PointerPointer
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.nio.ByteOrder

/**
 * Target that receives decoded BGRA frames as double-buffered [BufferedImage]s for display.
 */
interface VideoFrameSink {
    fun submitFrame(width: Int, height: Int, bgraBytes: BytePointer, expectedBytes: Int)
}

/**
 * Simple reusable double-buffered [BufferedImage] holder for tear-free 60fps Swing painting.
 */
class DoubleBufferedFrameHolder : VideoFrameSink {
    private val lock = Any()
    private var frontImage: BufferedImage? = null
    private var backImage: BufferedImage? = null
    var onNewFrame: (() -> Unit)? = null

    override fun submitFrame(width: Int, height: Int, bgraBytes: BytePointer, expectedBytes: Int) {
        if (width <= 0 || height <= 0) return
        val pixelCount = width * height
        if (expectedBytes < pixelCount * 4) return

        synchronized(lock) {
            var target = backImage
            if (target == null || target.width != width || target.height != height) {
                target = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
                backImage = target
            }
            val destInts = (target.raster.dataBuffer as DataBufferInt).data
            val intView = bgraBytes.asByteBuffer().order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            intView.get(destInts, 0, pixelCount)

            val prevFront = frontImage
            frontImage = target
            backImage = if (prevFront != null && prevFront.width == width && prevFront.height == height) {
                prevFront
            } else {
                null
            }
        }
        onNewFrame?.invoke()
    }

    fun currentFrame(): BufferedImage? = synchronized(lock) { frontImage }

    fun clear() {
        synchronized(lock) {
            frontImage = null
            backImage = null
        }
    }
}

/**
 * Low-latency H.264 decoder for Windows powered by FFmpeg `libavcodec` + `libswscale`.
 *
 * Uses `AV_CODEC_FLAG_LOW_DELAY` + `FF_THREAD_SLICE` (slice threading adds zero frame buffering
 * latency, unlike frame threading) so interactive iPhone/iPad mirroring feels instantaneous.
 */
class FfmpegVideoDecoder(
    private val frameSink: VideoFrameSink
) : MirrorVideoDecoder {

    private var ctx: AVCodecContext? = null
    private var pkt: AVPacket? = null
    private var frame: AVFrame? = null
    private var sws: SwsContext? = null
    private var bgraBuf: BytePointer? = null
    private var bgraCap = 0
    private var lastW = 0
    private var lastH = 0
    private var lastFmt = -1
    private var initialized = false

    @Volatile
    override var isHealthy: Boolean = true
        private set

    override fun initialize(spsAnnexB: ByteArray, ppsAnnexB: ByteArray, width: Int, height: Int) {
        if (initialized) return

        val parsed = H264SpsParser.parse(spsAnnexB)
        val (initW, initH) = parsed?.takeIf { H264SpsParser.isPlausibleSize(it.first, it.second) }
            ?: (width to height)
        StreamStats.videoWidth = initW
        StreamStats.videoHeight = initH

        try {
            val codec = avcodec_find_decoder(AV_CODEC_ID_H264)
                ?: error("FFmpeg H.264 decoder not found")
            val c = avcodec_alloc_context3(codec)
                ?: error("avcodec_alloc_context3 failed")

            c.flags(c.flags() or AV_CODEC_FLAG_LOW_DELAY)
            c.flags2(c.flags2() or AV_CODEC_FLAG2_FAST)
            c.thread_type(AVCodecContext.FF_THREAD_SLICE)
            c.thread_count(Runtime.getRuntime().availableProcessors().coerceIn(2, 8))

            val extradata = spsAnnexB + ppsAnnexB
            if (extradata.isNotEmpty()) {
                val extraPtr = BytePointer(av_mallocz((extradata.size + AV_INPUT_BUFFER_PADDING_SIZE).toLong()))
                extraPtr.put(extradata, 0, extradata.size)
                c.extradata(extraPtr)
                c.extradata_size(extradata.size)
            }

            val rc = avcodec_open2(c, codec, null as AVDictionary?)
            if (rc < 0) {
                avcodec_free_context(c)
                error("avcodec_open2(H264) failed rc=$rc")
            }

            ctx = c
            pkt = av_packet_alloc()
            frame = av_frame_alloc()
            initialized = true
            isHealthy = true
            Logger.i("FFmpeg H.264 decoder initialized (${initW}x${initH} hint)")
        } catch (e: Exception) {
            Logger.e("Failed initializing FFmpeg H.264 decoder", e)
            isHealthy = false
            release()
        }
    }

    override fun decodeNalUnit(nalUnit: ByteArray, presentationTimeUs: Long) {
        val c = ctx ?: return
        val p = pkt ?: return
        val f = frame ?: return
        if (nalUnit.isEmpty() || !isHealthy) return

        try {
            if (av_new_packet(p, nalUnit.size) < 0) return
            p.data().put(nalUnit, 0, nalUnit.size)
            p.pts(presentationTimeUs)

            val sendRc = avcodec_send_packet(c, p)
            av_packet_unref(p)
            if (sendRc < 0 && sendRc != AVERROR_EAGAIN()) {
                return
            }

            while (avcodec_receive_frame(c, f) >= 0) {
                renderFrame(f)
                av_frame_unref(f)
            }
        } catch (e: Exception) {
            Logger.e("FFmpeg H.264 decode error", e)
            isHealthy = false
        }
    }

    private fun renderFrame(f: AVFrame) {
        val w = f.width()
        val h = f.height()
        val fmt = f.format()
        if (!H264SpsParser.isPlausibleSize(w, h)) return

        if (w != StreamStats.videoWidth || h != StreamStats.videoHeight) {
            StreamStats.videoWidth = w
            StreamStats.videoHeight = h
            StreamStats.videoRes = "${w}x${h}"
            Logger.i("Video output size ${w}x$h")
        }

        if (sws == null || w != lastW || h != lastH || fmt != lastFmt) {
            sws = sws_getCachedContext(
                sws,
                w, h, fmt,
                w, h, AV_PIX_FMT_BGRA,
                SWS_BILINEAR,
                null, null, null as DoublePointer?
            )
            lastW = w
            lastH = h
            lastFmt = fmt
        }

        val needed = w * h * 4
        if (bgraBuf == null || bgraCap < needed) {
            bgraBuf?.close()
            bgraCap = needed
            bgraBuf = BytePointer(needed.toLong())
        }
        val outPtr = bgraBuf ?: return
        val swsCtx = sws ?: return

        val dstData = PointerPointer<BytePointer>(1L).put(0L, outPtr)
        val dstLinesize = IntPointer(1L).put(0L, w * 4)
        sws_scale(swsCtx, f.data(), f.linesize(), 0, h, dstData, dstLinesize)
        dstData.close()
        dstLinesize.close()

        frameSink.submitFrame(w, h, outPtr, needed)
    }

    override fun release() {
        initialized = false
        runCatching { sws?.let { sws_freeContext(it) } }
        runCatching { bgraBuf?.close() }
        runCatching { frame?.let { av_frame_free(it) } }
        runCatching { pkt?.let { av_packet_free(it) } }
        runCatching { ctx?.let { avcodec_free_context(it) } }
        sws = null
        bgraBuf = null
        bgraCap = 0
        frame = null
        pkt = null
        ctx = null
    }

    private fun AVERROR_EAGAIN(): Int = -11
}
