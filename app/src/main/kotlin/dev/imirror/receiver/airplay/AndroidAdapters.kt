package dev.imirror.receiver.airplay

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.view.Surface
import dev.imirror.receiver.airplay.handshake.AlacDecoder
import dev.imirror.receiver.airplay.handshake.AudioStreamServer
import dev.imirror.receiver.airplay.handshake.DeviceIdentity
import dev.imirror.receiver.airplay.handshake.KeyValueStore
import dev.imirror.receiver.airplay.handshake.MirrorAudioOutput
import dev.imirror.receiver.airplay.handshake.MirrorVideoDecoder
import dev.imirror.receiver.util.Logger
import dev.imirror.receiver.util.NetworkUtils
import java.nio.ByteBuffer

/**
 * Android SharedPreferences adapter for [KeyValueStore].
 */
class SharedPreferencesKeyValueStore(
    context: Context,
    prefsName: String
) : KeyValueStore {
    private val prefs = context.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun getString(key: String): String? = prefs.getString(key, null)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getInt(key: String, default: Int): Int = prefs.getInt(key, default)

    override fun putInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).apply()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).apply()
    }

    override fun allKeys(): Set<String> = prefs.all.keys
}

fun androidDeviceIdentity(context: Context): DeviceIdentity = DeviceIdentity(
    deviceName = NetworkUtils.getDeviceName(context),
    macAddress = NetworkUtils.getMacAddress(),
    persistentUuid = NetworkUtils.getPersistentUuid(context),
)

/**
 * Android hardware H.264 decoder adapter backed by [VideoDecoder] + [Surface].
 */
class AndroidMirrorVideoDecoder(surface: Surface) : MirrorVideoDecoder {
    private val decoder = VideoDecoder(surface)

    override val isHealthy: Boolean
        get() = decoder.isHealthy

    override fun initialize(spsAnnexB: ByteArray, ppsAnnexB: ByteArray, width: Int, height: Int) {
        decoder.initialize(spsAnnexB, ppsAnnexB, width, height)
    }

    override fun decodeNalUnit(nalUnit: ByteArray, presentationTimeUs: Long) {
        decoder.decodeNalUnit(nalUnit, presentationTimeUs)
    }

    override fun release() {
        decoder.release()
    }
}

/**
 * Android mirroring audio decoder + PCM output backed by MediaCodec (AAC-ELD/AAC-LC),
 * [AlacDecoder] (ALAC), and [AudioTrack].
 */
class AndroidMirrorAudioOutput : MirrorAudioOutput {
    private var codec: MediaCodec? = null
    private var alac: AlacDecoder? = null
    private var audioTrack: AudioTrack? = null
    private var firstPcm = true
    @Volatile private var volumeGain = 1f

    override fun initialize(codecType: Int, sampleRate: Int, channels: Int, framesPerPacket: Int) {
        if (codecType == AudioStreamServer.CT_ALAC) {
            alac = AlacDecoder(sampleRate, channels, framesPerPacket)
            Logger.i("Audio decoder: ALAC ${sampleRate}Hz x$channels spf=$framesPerPacket (ct=2)")
        } else {
            val isAacLc = codecType == AudioStreamServer.CT_AAC_LC
            val profile = if (isAacLc) MediaCodecInfo.CodecProfileLevel.AACObjectLC
            else MediaCodecInfo.CodecProfileLevel.AACObjectELD
            val asc = if (isAacLc) AudioStreamServer.buildAacLcAsc(sampleRate, channels)
            else AudioStreamServer.buildAacEldAsc(sampleRate, channels)
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, profile)
                setByteBuffer("csd-0", ByteBuffer.wrap(asc))
            }
            codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, 0)
                start()
            }
            Logger.i("Audio decoder: ${if (isAacLc) "AAC-LC" else "AAC-ELD"} ${sampleRate}Hz x$channels (ct=$codecType)")
        }

        val channelMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelMask)
                    .build()
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
            .also { it.setVolume(volumeGain); it.play() }
    }

    override fun decodeAndPlay(decryptedFrame: ByteArray) {
        val alacDec = alac
        if (alacDec != null) {
            val pcm = alacDec.decode(decryptedFrame) ?: return
            if (firstPcm) { Logger.i("Audio: first decoded ALAC PCM (${pcm.size}B) -> AudioTrack"); firstPcm = false }
            audioTrack?.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
            return
        }

        val mc = codec ?: return
        val inIdx = mc.dequeueInputBuffer(10_000)
        if (inIdx >= 0) {
            mc.getInputBuffer(inIdx)!!.apply { clear(); put(decryptedFrame) }
            mc.queueInputBuffer(inIdx, 0, decryptedFrame.size, 0, 0)
        }
        val info = MediaCodec.BufferInfo()
        var outIdx = mc.dequeueOutputBuffer(info, 0)
        while (outIdx >= 0) {
            val outBuf: ByteBuffer = mc.getOutputBuffer(outIdx)!!
            val pcm = ByteArray(info.size)
            outBuf.position(info.offset); outBuf.get(pcm)
            if (firstPcm) { Logger.i("Audio: first decoded PCM (${pcm.size}B) -> AudioTrack"); firstPcm = false }
            audioTrack?.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
            mc.releaseOutputBuffer(outIdx, false)
            outIdx = mc.dequeueOutputBuffer(info, 0)
        }
    }

    override fun setVolume(volumeGain: Float) {
        this.volumeGain = volumeGain
        runCatching { audioTrack?.setVolume(volumeGain) }
    }

    override fun release() {
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        runCatching { alac?.close() }
        runCatching { audioTrack?.stop() }
        runCatching { audioTrack?.release() }
        codec = null
        alac = null
        audioTrack = null
    }
}
