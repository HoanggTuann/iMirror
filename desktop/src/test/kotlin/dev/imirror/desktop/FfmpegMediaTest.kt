package dev.imirror.desktop

import dev.imirror.desktop.media.DoubleBufferedFrameHolder
import dev.imirror.desktop.media.FfmpegAudioCodecDecoder
import dev.imirror.desktop.media.FfmpegVideoDecoder
import dev.imirror.desktop.media.buildAlacMp4Extradata
import dev.imirror.desktop.ui.AppIcon
import dev.imirror.receiver.airplay.StreamStats
import dev.imirror.receiver.airplay.handshake.AudioStreamServer
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_AAC
import org.bytedeco.ffmpeg.global.avcodec.AV_CODEC_ID_ALAC
import org.bytedeco.javacpp.BytePointer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FfmpegMediaTest {

    @Test
    fun `FfmpegVideoDecoder initializes cleanly with SPS and PPS`() {
        val holder = DoubleBufferedFrameHolder()
        val dec = FfmpegVideoDecoder(holder)
        // Real 1920x1080 High Profile SPS + PPS (with start codes)
        val sps = byteArrayOf(
            0x00, 0x00, 0x00, 0x01,
            0x67, 0x64, 0x00, 0x2A, 0xAC.toByte(), 0xD9.toByte(), 0x40, 0x78,
            0x02, 0x27, 0xE5.toByte(), 0xC0.toByte(), 0x44, 0x00, 0x00, 0x03,
            0x00, 0x04, 0x00, 0x00, 0x03, 0x00, 0xF0.toByte(), 0x3C, 0x60, 0xC6.toByte(), 0x58
        )
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xEB.toByte(), 0xE3.toByte(), 0xCB.toByte(), 0x22, 0xC0.toByte())

        dec.initialize(sps, pps, 1920, 1080)
        assertTrue(dec.isHealthy)
        assertEquals(1920, StreamStats.videoWidth)
        assertEquals(1080, StreamStats.videoHeight)
        dec.release()
    }

    @Test
    fun `FfmpegAudioCodecDecoder opens AAC-ELD, AAC-LC, and ALAC cleanly`() {
        val eld = FfmpegAudioCodecDecoder(
            AV_CODEC_ID_AAC,
            AudioStreamServer.buildAacEldAsc(44100, 2),
            44100,
            2
        )
        eld.close()

        val lc = FfmpegAudioCodecDecoder(
            AV_CODEC_ID_AAC,
            AudioStreamServer.buildAacLcAsc(44100, 2),
            44100,
            2
        )
        lc.close()

        val alac = FfmpegAudioCodecDecoder(
            AV_CODEC_ID_ALAC,
            buildAlacMp4Extradata(44100, 2, 352),
            44100,
            2
        )
        alac.close()
    }

    @Test
    fun `DoubleBufferedFrameHolder stores and swaps frames cleanly`() {
        val holder = DoubleBufferedFrameHolder()
        val pixels = ByteArray(16 * 16 * 4) { 0x7F }
        val ptr = BytePointer(*pixels)
        holder.submitFrame(16, 16, ptr, pixels.size)
        ptr.close()

        val frame = holder.currentFrame()
        assertNotNull(frame)
        assertEquals(16, frame!!.width)
        assertEquals(16, frame.height)
    }

    @Test
    fun `AppIcon generates valid Windows ICO bytes`() {
        val ico = AppIcon.buildIcoBytes()
        assertTrue(ico.size > 1000)
        assertEquals(0, ico[0].toInt())
        assertEquals(0, ico[1].toInt())
        assertEquals(1, ico[2].toInt())
        assertEquals(0, ico[3].toInt())
        assertEquals(6, ico[4].toInt())
    }
}
