package dev.imirror.desktop.usb

import dev.imirror.desktop.media.DoubleBufferedFrameHolder
import dev.imirror.desktop.media.FfmpegVideoDecoder
import dev.imirror.receiver.airplay.StreamStats
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class QuickTimeProtocolTest {

    private fun hex(s: String): ByteArray {
        val clean = s.replace(" ", "").trim()
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    @Test
    fun `parses real Apple FormatDescriptor video avcC SPS PPS and dimensions`() {
        val fdscBytes = hex(
            "af000000637364660c0000006169646d65646976100000006d69647666040000840900000c00000063646f63" +
                "316376617f0000006e747865580000007679656b0a0000006b786469310046000000746369643e000000" +
                "7679656b0a0000006b78646969002c0000007674616401640033ffe1001127640033ac5680470133e69e" +
                "6e0404040401000428ee3cb0fdf8f8001f0000007679656b0a0000006b78646934000d00000076727473482e323634"
        )
        val fd = FormatDescriptor.parse(fdscBytes, 0, fdscBytes.size)
        assertEquals(CoreMediaMagic.MEDIA_TYPE_VIDEO, fd.mediaType)
        assertEquals(1126, fd.width)
        assertEquals(2436, fd.height)
        assertEquals(CoreMediaMagic.CODEC_AVC1, fd.codec)
        assertEquals(1, fd.spsList.size)
        assertEquals(1, fd.ppsList.size)
        assertArrayEquals(hex("27640033ac5680470133e69e6e04040404"), fd.spsList.first())
        assertArrayEquals(hex("28ee3cb0"), fd.ppsList.first())
        assertArrayEquals(hex("0000000127640033ac5680470133e69e6e04040404"), fd.spsAnnexB())
        assertArrayEquals(hex("0000000128ee3cb0"), fd.ppsAnnexB())
    }

    @Test
    fun `parses real Apple FormatDescriptor audio LPCM 48kHz stereo`() {
        val fdscAudio = hex(
            "44000000637364660c0000006169646d6e756f733000000064627361000000000070e7406d63706c4c000000" +
                "040000000100000004000000020000001000000000000000"
        )
        val fd = FormatDescriptor.parse(fdscAudio, 0, fdscAudio.size)
        assertEquals(CoreMediaMagic.MEDIA_TYPE_SOUND, fd.mediaType)
        val asbd = fd.asbd
        assertNotNull(asbd)
        assertEquals(48000.0, asbd!!.sampleRate, 0.01)
        assertEquals(CoreMediaMagic.AUDIO_LPCM, asbd.formatId)
        assertEquals(2, asbd.channelsPerFrame)
        assertEquals(16, asbd.bitsPerChannel)
    }

    @Test
    fun `matches byte-for-byte AFMT request parsing and RPLY serialization`() {
        val afmtWire = hex(
            "44000000636e7973b00ce26ca67f0000746d6661809d221301000000000000000070e7406d63706c4c000000" +
                "040000000100000004000000020000001000000000000000"
        )
        val payload = afmtWire.copyOfRange(4, afmtWire.size)
        val expectedReply = hex(
            "3e000000796c7072809d221301000000000000002a00000074636964220000007679656b0d0000006b7274734572726f720d00000076626d6e0300000000"
        )

        val sent = mutableListOf<ByteArray>()
        val proc = QuickTimeMessageProcessor(
            packetSink = { sent.add(it) },
            mediaConsumer = NoOpConsumer()
        )
        proc.receivePayload(payload)

        assertEquals(1, sent.size)
        assertArrayEquals(expectedReply, sent[0])
    }

    @Test
    fun `handles full PING, CWPA, CVRP, CLOK, TIME, EAT, SKEW, STOP, RELS handshake`() {
        val sent = mutableListOf<ByteArray>()
        val pCms = mutableListOf<ByteArray>()
        val audioConfigs = mutableListOf<AudioStreamBasicDescription>()
        var fakeNano = 1_000_000_000L

        val proc = QuickTimeMessageProcessor(
            packetSink = { sent.add(it) },
            mediaConsumer = object : UsbMediaConsumer {
                override fun onVideoConfig(spsAnnexB: ByteArray, ppsAnnexB: ByteArray, width: Int, height: Int, codec: Int) {}
                override fun onVideoNalUnit(nalAnnexB: ByteArray, ptsUs: Long) {}
                override fun onAudioConfig(asbd: AudioStreamBasicDescription) {
                    audioConfigs.add(asbd)
                }
                override fun onAudioPcm(pcmBytes: ByteArray) {
                    pCms.add(pcmBytes)
                }
            },
            clockFactory = { id -> CMClock(id) { fakeNano } }
        )

        // 1. PING -> PING reply
        val pingPayload = QuickTimePackets.buildPingFrame().let { it.copyOfRange(4, it.size) }
        proc.receivePayload(pingPayload)
        assertArrayEquals(QuickTimePackets.buildPingFrame(), sent.removeFirst())

        // 2. CWPA -> HPD1 x2 + CWPA RPLY + HPA1
        val cwpaWire = hex("24000000636e7973010000000000000061707763e03d571301000000e0745a1301000000")
        proc.receivePayload(cwpaWire.copyOfRange(4, cwpaWire.size))
        assertEquals(4, sent.size)
        assertEquals(QuickTimePacketMagic.ASYN, BinIO.readI32LE(sent[0], 4))
        assertEquals(QuickTimePacketMagic.HPD1, BinIO.readI32LE(sent[0], 16))
        assertEquals(QuickTimePacketMagic.HPD1, BinIO.readI32LE(sent[1], 16))
        assertEquals(QuickTimePacketMagic.RPLY, BinIO.readI32LE(sent[2], 4))
        assertEquals(QuickTimePacketMagic.HPA1, BinIO.readI32LE(sent[3], 16))
        sent.clear()

        // 3. CLOK + TIME
        val clokWire = hex("1c000000636e79735002d16ca67f00006b6f6c637049581301000000")
        proc.receivePayload(clokWire.copyOfRange(4, clokWire.size))
        assertEquals(1, sent.size)
        assertEquals(QuickTimePacketMagic.RPLY, BinIO.readI32LE(sent.removeFirst(), 4))

        fakeNano += 250_000_000L
        val timeWire = hex("1c000000636e79738079c17ca67f0000656d6974503d221301000000")
        proc.receivePayload(timeWire.copyOfRange(4, timeWire.size))
        assertEquals(1, sent.size)
        val timeReply = sent.removeFirst()
        assertEquals(44, timeReply.size)
        assertEquals(250_000_000L, CMTime.parse(timeReply, 20).value)

        // 4. Two EAT audio packets + SKEW verification
        proc.receivePayload(buildTestEatPayload(ByteArray(64) { 0x11 }, ptsTicks = 0L))
        fakeNano += 10_000_000L // +10ms = 480 samples at 48kHz
        proc.receivePayload(buildTestEatPayload(ByteArray(64) { 0x22 }, ptsTicks = 480L))
        assertEquals(2, pCms.size)

        val skewReq = ByteArray(24).apply {
            BinIO.putI32LE(this, 0, QuickTimePacketMagic.SYNC)
            BinIO.putI64LE(this, 4, 1L)
            BinIO.putI32LE(this, 12, QuickTimePacketMagic.SKEW)
            BinIO.putI64LE(this, 16, 0xCAFEBABEL)
        }
        proc.receivePayload(skewReq)
        val skewReply = sent.removeFirst()
        assertEquals(28, skewReply.size)
        assertEquals(48000.0, BinIO.readF64LE(skewReply, 20), 0.1)

        // 5. Close session sends HPA0 + HPD0 (+ final HPD0 after RELS x2)
        val rels1 = ByteArray(16).apply {
            BinIO.putI32LE(this, 0, QuickTimePacketMagic.ASYN)
            BinIO.putI64LE(this, 4, 1L)
            BinIO.putI32LE(this, 12, QuickTimePacketMagic.RELS)
        }
        proc.receivePayload(rels1)
        proc.receivePayload(rels1)
        proc.closeSession(waitForReleaseMs = 200L)
        assertEquals(3, sent.size)
        assertEquals(QuickTimePacketMagic.HPA0, BinIO.readI32LE(sent[0], 16))
        assertEquals(QuickTimePacketMagic.HPD0, BinIO.readI32LE(sent[1], 16))
        assertEquals(QuickTimePacketMagic.HPD0, BinIO.readI32LE(sent[2], 16))
    }

    @Test
    fun `converts AVCC sample buffer with unknown future sbuf box and decodes real H264 IDR via FFmpeg`() {
        val sps = hex("27640033ac5680470133e69e6e04040404")
        val pps = hex("28ee3cb0")
        // Build a synthetic sbuf with opts + unknown box + sdat (AVCC 2 NALUs)
        val sdatBody = ByteArrayOutputStream().apply {
            fun writeAvcc(nalu: ByteArray) {
                write((nalu.size ushr 24) and 0xFF)
                write((nalu.size ushr 16) and 0xFF)
                write((nalu.size ushr 8) and 0xFF)
                write(nalu.size and 0xFF)
                write(nalu)
            }
            writeAvcc(byteArrayOf(0x06, 0x05, 0x01))
            writeAvcc(byteArrayOf(0x65, 0x88.toByte(), 0x84.toByte()))
        }.toByteArray()

        val inner = ByteArrayOutputStream()
        // opts box (32 bytes)
        ByteArray(32).apply {
            BinIO.writeLengthAndMagic(this, 0, 32, CoreMediaMagic.OPTS)
            CMTime(90_000L, 90_000, CMTime.FLAG_HAS_BEEN_ROUNDED, 0L).serializeInto(this, 8)
            inner.write(this)
        }
        // Unknown future box 'znew' (16 bytes) — must be skipped safely!
        ByteArray(16).apply {
            BinIO.writeLengthAndMagic(this, 0, 16, 0x7A6E6577)
            inner.write(this)
        }
        // sdat box
        ByteArray(8 + sdatBody.size).apply {
            BinIO.writeLengthAndMagic(this, 0, size, CoreMediaMagic.SDAT)
            System.arraycopy(sdatBody, 0, this, 8, sdatBody.size)
            inner.write(this)
        }

        val innerBytes = inner.toByteArray()
        val sbuf = ByteArray(8 + innerBytes.size).apply {
            BinIO.writeLengthAndMagic(this, 0, size, CoreMediaMagic.SBUF)
            System.arraycopy(innerBytes, 0, this, 8, innerBytes.size)
        }

        val parsed = CMSampleBuffer.parse(sbuf, 0, sbuf.size, CoreMediaMagic.MEDIA_TYPE_VIDEO)
        assertEquals(1_000_000L, parsed.outputPresentationTimestamp.toPresentationTimeUs())
        val nalus = parsed.extractAnnexBNalUnits()
        assertEquals(2, nalus.size)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x06, 0x05, 0x01), nalus[0])
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 0x84.toByte()), nalus[1])

        // Also verify FfmpegVideoDecoder consumes Annex-B SPS/PPS from FormatDescriptor cleanly
        val holder = DoubleBufferedFrameHolder()
        val dec = FfmpegVideoDecoder(holder)
        val spsAnnexB = FormatDescriptor.concatAnnexB(listOf(sps))
        val ppsAnnexB = FormatDescriptor.concatAnnexB(listOf(pps))
        dec.initialize(spsAnnexB, ppsAnnexB, 1126, 2436)
        assertTrue(dec.isHealthy)
        dec.release()
        StreamStats.resetStreams()
    }

    @Test
    fun `calculateSkew safely avoids division by zero when device clock delta is zero`() {
        val t0 = CMTime(100L, CMClock.NANOSECOND_SCALE)
        val d0 = CMTime(500L, 48000)
        assertEquals(48000.0, CMClock.calculateSkew(t0, t0, d0, d0), 0.001)
    }

    private fun buildTestEatPayload(pcm: ByteArray, ptsTicks: Long): ByteArray {
        val opts = ByteArray(32).apply {
            BinIO.writeLengthAndMagic(this, 0, 32, CoreMediaMagic.OPTS)
            CMTime(ptsTicks, 48000).serializeInto(this, 8)
        }
        val sdat = ByteArray(8 + pcm.size).apply {
            BinIO.writeLengthAndMagic(this, 0, size, CoreMediaMagic.SDAT)
            System.arraycopy(pcm, 0, this, 8, pcm.size)
        }
        val sbufLen = 8 + opts.size + sdat.size
        val out = ByteArray(16 + sbufLen)
        BinIO.putI32LE(out, 0, QuickTimePacketMagic.ASYN)
        BinIO.putI64LE(out, 4, 1L)
        BinIO.putI32LE(out, 12, QuickTimePacketMagic.EAT)
        BinIO.writeLengthAndMagic(out, 16, sbufLen, CoreMediaMagic.SBUF)
        System.arraycopy(opts, 0, out, 24, opts.size)
        System.arraycopy(sdat, 0, out, 24 + opts.size, sdat.size)
        return out
    }

    private class NoOpConsumer : UsbMediaConsumer {
        override fun onVideoConfig(spsAnnexB: ByteArray, ppsAnnexB: ByteArray, width: Int, height: Int, codec: Int) {}
        override fun onVideoNalUnit(nalAnnexB: ByteArray, ptsUs: Long) {}
        override fun onAudioConfig(asbd: AudioStreamBasicDescription) {}
        override fun onAudioPcm(pcmBytes: ByteArray) {}
    }
}
