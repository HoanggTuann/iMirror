package dev.imirror.receiver.airplay

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import dev.imirror.receiver.util.Logger

/**
 * AudioPlayer — Decrypts and plays the legacy RAOP AirPlay audio stream via [RaopAudioDecoder]
 * and Android [AudioTrack].
 */
class AudioPlayer {

    private var audioTrack: AudioTrack? = null
    private val decoder = RaopAudioDecoder()

    @Volatile
    private var isInitialized = false

    fun initialize(
        aesKey: ByteArray?,
        aesIv: ByteArray?,
        sampleRate: Int,
        channels: Int,
        codec: AudioCodec = AudioCodec.UNKNOWN,
        alacFramesPerPacket: Int = 352,
    ) {
        if (isInitialized) {
            Logger.w("AudioPlayer.initialize() called twice — ignoring")
            return
        }

        decoder.validateAndInit(aesKey, aesIv, sampleRate, channels, codec, alacFramesPerPacket)
        initializeAudioTrack(sampleRate, channels)
        isInitialized = true
    }

    fun playAudioPacket(rtpPacket: ByteArray) {
        if (!isInitialized) {
            Logger.w("playAudioPacket() called but AudioPlayer not initialized")
            return
        }

        try {
            val pcm = decoder.decodeRtpPacket(rtpPacket) ?: return
            audioTrack?.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
        } catch (e: Exception) {
            Logger.e("Error playing audio packet", e)
        }
    }

    fun release() {
        Logger.d("Releasing AudioPlayer")
        try {
            audioTrack?.stop()
            audioTrack?.release()
        } catch (e: Exception) {
            Logger.e("Error releasing AudioTrack (non-fatal)", e)
        } finally {
            decoder.release()
            audioTrack = null
            isInitialized = false
        }
    }

    private fun initializeAudioTrack(sampleRate: Int, channels: Int) {
        val channelConfig = when (channels) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            else -> {
                Logger.w("Unsupported channel count: $channels — defaulting to stereo")
                AudioFormat.CHANNEL_OUT_STEREO
            }
        }

        val minBufferSize = AudioTrack.getMinBufferSize(
            sampleRate,
            channelConfig,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSize = minBufferSize * 2

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setChannelMask(channelConfig)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack!!.play()
        Logger.d("AudioTrack initialized: ${sampleRate}Hz, $channels ch, buffer=$bufferSize bytes")
    }
}
