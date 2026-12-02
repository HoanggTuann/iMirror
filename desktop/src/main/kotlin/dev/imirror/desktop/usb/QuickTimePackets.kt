package dev.imirror.desktop.usb

/**
 * Packet markers and binary serializers/deserializers for the Apple QuickTime USB protocol.
 *
 * Outbound packet builders always include the leading 4-byte LE total frame length (`>= 16`)
 * expected on the USB bulk OUT endpoint. Inbound packet payloads start after the 4-byte frame
 * length header (matching `NativeUsbBridge.nativeReadFramePacket`).
 */
object QuickTimePacketMagic {
    const val PING = 0x70696E67 // 'ping'
    const val SYNC = 0x73796E63 // 'sync'
    const val ASYN = 0x6173796E // 'asyn'
    const val RPLY = 0x72706C79 // 'rply'

    // SYNC subtypes
    const val CWPA = 0x63777061 // 'cwpa'
    const val AFMT = 0x61666D74 // 'afmt'
    const val CVRP = 0x63767270 // 'cvrp'
    const val CLOK = 0x636C6F6B // 'clok'
    const val TIME = 0x74696D65 // 'time'
    const val SKEW = 0x736B6577 // 'skew'
    const val OG = 0x676F2120   // 'go! '
    const val STOP = 0x73746F70 // 'stop'

    // ASYN subtypes
    const val FEED = 0x66656564 // 'feed'
    const val EAT = 0x65617421  // 'eat!'
    const val SPRP = 0x73707270 // 'sprp'
    const val SRAT = 0x73726174 // 'srat'
    const val TBAS = 0x74626173 // 'tbas'
    const val TJMP = 0x746A6D70 // 'tjmp'
    const val RELS = 0x72656C73 // 'rels'
    const val HPD1 = 0x68706431 // 'hpd1'
    const val HPA1 = 0x68706131 // 'hpa1'
    const val NEED = 0x6E656564 // 'need'
    const val HPD0 = 0x68706430 // 'hpd0'
    const val HPA0 = 0x68706130 // 'hpa0'

    const val EMPTY_CF_TYPE = 1L
    const val PING_HEADER = 0x00000001_00000000L
}

sealed interface QuickTimePacket {
    data class Ping(val rawClockRef: Long) : QuickTimePacket
    data class SyncCwpa(val clockRef: Long, val correlationId: Long, val deviceClockRef: Long) : QuickTimePacket
    data class SyncAfmt(val clockRef: Long, val correlationId: Long, val asbd: AudioStreamBasicDescription) : QuickTimePacket
    data class SyncCvrp(val clockRef: Long, val correlationId: Long, val deviceClockRef: Long, val payload: StringKeyDict) : QuickTimePacket
    data class SyncClok(val clockRef: Long, val correlationId: Long) : QuickTimePacket
    data class SyncTime(val clockRef: Long, val correlationId: Long) : QuickTimePacket
    data class SyncSkew(val clockRef: Long, val correlationId: Long) : QuickTimePacket
    data class SyncOg(val clockRef: Long, val correlationId: Long, val unknown: Long) : QuickTimePacket
    data class SyncStop(val clockRef: Long, val correlationId: Long) : QuickTimePacket
    data class AsynSampleBuf(val clockRef: Long, val subtype: Int, val sampleBuffer: CMSampleBuffer) : QuickTimePacket
    data class AsynRels(val clockRef: Long) : QuickTimePacket
    data class AsynInfo(val clockRef: Long, val subtype: Int) : QuickTimePacket
    data class Unknown(val magic: Int, val subtype: Int) : QuickTimePacket
}

object QuickTimePackets {
    fun parsePayload(data: ByteArray): QuickTimePacket {
        require(data.size >= 12) { "Packet too short: ${data.size} bytes" }
        val magic = BinIO.readI32LE(data, 0)
        val clockRef = BinIO.readI64LE(data, 4)

        if (magic == QuickTimePacketMagic.PING) {
            return QuickTimePacket.Ping(clockRef)
        }
        require(data.size >= 16) { "Packet too short for subtype: ${data.size} bytes" }
        val subtype = BinIO.readI32LE(data, 12)

        return when (magic) {
            QuickTimePacketMagic.SYNC -> parseSync(data, clockRef, subtype)
            QuickTimePacketMagic.ASYN -> parseAsyn(data, clockRef, subtype)
            else -> QuickTimePacket.Unknown(magic, subtype)
        }
    }

    private fun parseSync(data: ByteArray, clockRef: Long, subtype: Int): QuickTimePacket {
        require(data.size >= 24) { "SYNC packet truncated: ${data.size} bytes" }
        val correlationId = BinIO.readI64LE(data, 16)
        val payloadOff = 24
        return when (subtype) {
            QuickTimePacketMagic.CWPA -> {
                require(data.size >= 32) { "CWPA truncated" }
                QuickTimePacket.SyncCwpa(clockRef, correlationId, BinIO.readI64LE(data, payloadOff))
            }
            QuickTimePacketMagic.AFMT -> {
                val asbd = AudioStreamBasicDescription.parse(data, payloadOff, data.size - payloadOff)
                QuickTimePacket.SyncAfmt(clockRef, correlationId, asbd)
            }
            QuickTimePacketMagic.CVRP -> {
                require(data.size >= 32) { "CVRP truncated" }
                val deviceClockRef = BinIO.readI64LE(data, payloadOff)
                val dict = StringKeyDict.parse(data, payloadOff + 8, data.size)
                QuickTimePacket.SyncCvrp(clockRef, correlationId, deviceClockRef, dict)
            }
            QuickTimePacketMagic.CLOK -> QuickTimePacket.SyncClok(clockRef, correlationId)
            QuickTimePacketMagic.TIME -> QuickTimePacket.SyncTime(clockRef, correlationId)
            QuickTimePacketMagic.SKEW -> QuickTimePacket.SyncSkew(clockRef, correlationId)
            QuickTimePacketMagic.OG -> {
                val unk = if (data.size >= payloadOff + 4) BinIO.readU32LE(data, payloadOff) else 0L
                QuickTimePacket.SyncOg(clockRef, correlationId, unk)
            }
            QuickTimePacketMagic.STOP -> QuickTimePacket.SyncStop(clockRef, correlationId)
            else -> QuickTimePacket.Unknown(QuickTimePacketMagic.SYNC, subtype)
        }
    }

    private fun parseAsyn(data: ByteArray, clockRef: Long, subtype: Int): QuickTimePacket = when (subtype) {
        QuickTimePacketMagic.FEED -> {
            val sbuf = CMSampleBuffer.parse(data, 16, data.size, CoreMediaMagic.MEDIA_TYPE_VIDEO)
            QuickTimePacket.AsynSampleBuf(clockRef, subtype, sbuf)
        }
        QuickTimePacketMagic.EAT -> {
            val sbuf = CMSampleBuffer.parse(data, 16, data.size, CoreMediaMagic.MEDIA_TYPE_SOUND)
            QuickTimePacket.AsynSampleBuf(clockRef, subtype, sbuf)
        }
        QuickTimePacketMagic.RELS -> QuickTimePacket.AsynRels(clockRef)
        QuickTimePacketMagic.SPRP,
        QuickTimePacketMagic.SRAT,
        QuickTimePacketMagic.TBAS,
        QuickTimePacketMagic.TJMP -> QuickTimePacket.AsynInfo(clockRef, subtype)
        else -> QuickTimePacket.Unknown(QuickTimePacketMagic.ASYN, subtype)
    }

    fun buildPingFrame(): ByteArray = ByteArray(16).apply {
        BinIO.putI32LE(this, 0, 16)
        BinIO.putI32LE(this, 4, QuickTimePacketMagic.PING)
        BinIO.putI64LE(this, 8, QuickTimePacketMagic.PING_HEADER)
    }

    fun buildClockRefReplyFrame(correlationId: Long, clockRef: Long): ByteArray = ByteArray(28).apply {
        BinIO.putI32LE(this, 0, 28)
        BinIO.putI32LE(this, 4, QuickTimePacketMagic.RPLY)
        BinIO.putI64LE(this, 8, correlationId)
        BinIO.putI32LE(this, 16, 0)
        BinIO.putI64LE(this, 20, clockRef)
    }

    fun buildTimeReplyFrame(correlationId: Long, time: CMTime): ByteArray = ByteArray(44).apply {
        BinIO.putI32LE(this, 0, 44)
        BinIO.putI32LE(this, 4, QuickTimePacketMagic.RPLY)
        BinIO.putI64LE(this, 8, correlationId)
        BinIO.putI32LE(this, 16, 0)
        time.serializeInto(this, 20)
    }

    fun buildAfmtReplyFrame(correlationId: Long): ByteArray {
        val dictBytes = StringKeyDict(
            listOf("Error" to NsNumber.fromUInt32(0L))
        ).serialize()
        return ByteArray(20 + dictBytes.size).apply {
            BinIO.putI32LE(this, 0, size)
            BinIO.putI32LE(this, 4, QuickTimePacketMagic.RPLY)
            BinIO.putI64LE(this, 8, correlationId)
            BinIO.putI32LE(this, 16, 0)
            System.arraycopy(dictBytes, 0, this, 20, dictBytes.size)
        }
    }

    fun buildSkewReplyFrame(correlationId: Long, skew: Double): ByteArray = ByteArray(28).apply {
        BinIO.putI32LE(this, 0, 28)
        BinIO.putI32LE(this, 4, QuickTimePacketMagic.RPLY)
        BinIO.putI64LE(this, 8, correlationId)
        BinIO.putI32LE(this, 16, 0)
        BinIO.putF64LE(this, 20, skew)
    }

    fun buildOgReplyFrame(correlationId: Long): ByteArray = ByteArray(24).apply {
        BinIO.putI32LE(this, 0, 24)
        BinIO.putI32LE(this, 4, QuickTimePacketMagic.RPLY)
        BinIO.putI64LE(this, 8, correlationId)
        BinIO.putI64LE(this, 16, 0L)
    }

    fun buildStopReplyFrame(correlationId: Long): ByteArray = ByteArray(24).apply {
        BinIO.putI32LE(this, 0, 24)
        BinIO.putI32LE(this, 4, QuickTimePacketMagic.RPLY)
        BinIO.putI64LE(this, 8, correlationId)
        BinIO.putI64LE(this, 16, 0L)
    }

    fun buildHpd1Frame(displayWidth: Double = 1920.0, displayHeight: Double = 1200.0): ByteArray {
        val displaySize = StringKeyDict(
            listOf(
                "Width" to NsNumber.fromFloat64(displayWidth),
                "Height" to NsNumber.fromFloat64(displayHeight),
            )
        )
        val root = StringKeyDict(
            listOf(
                "Valeria" to true,
                "HEVCDecoderSupports444" to true,
                "DisplaySize" to displaySize,
            )
        )
        return buildAsynDictFrame(root, QuickTimePacketMagic.HPD1, QuickTimePacketMagic.EMPTY_CF_TYPE)
    }

    fun buildHpa1Frame(audioClockRef: Long): ByteArray {
        val asbdBytes = AudioStreamBasicDescription.defaultLpcm48k().serialize56Bytes()
        val root = StringKeyDict(
            listOf(
                "BufferAheadInterval" to NsNumber.fromFloat64(0.07300000000000001),
                "deviceUID" to "Valeria",
                "ScreenLatency" to NsNumber.fromFloat64(0.04),
                "formats" to asbdBytes,
                "EDIDAC3Support" to NsNumber.fromUInt32(0L),
                "deviceName" to "Valeria",
            )
        )
        return buildAsynDictFrame(root, QuickTimePacketMagic.HPA1, audioClockRef)
    }

    fun buildNeedFrame(videoClockRef: Long): ByteArray = ByteArray(20).apply {
        BinIO.putI32LE(this, 0, 20)
        BinIO.putI32LE(this, 4, QuickTimePacketMagic.ASYN)
        BinIO.putI64LE(this, 8, videoClockRef)
        BinIO.putI32LE(this, 16, QuickTimePacketMagic.NEED)
    }

    fun buildHpd0Frame(): ByteArray = ByteArray(20).apply {
        BinIO.putI32LE(this, 0, 20)
        BinIO.putI32LE(this, 4, QuickTimePacketMagic.ASYN)
        BinIO.putI64LE(this, 8, QuickTimePacketMagic.EMPTY_CF_TYPE)
        BinIO.putI32LE(this, 16, QuickTimePacketMagic.HPD0)
    }

    fun buildHpa0Frame(audioClockRef: Long): ByteArray = ByteArray(20).apply {
        BinIO.putI32LE(this, 0, 20)
        BinIO.putI32LE(this, 4, QuickTimePacketMagic.ASYN)
        BinIO.putI64LE(this, 8, audioClockRef)
        BinIO.putI32LE(this, 16, QuickTimePacketMagic.HPA0)
    }

    private fun buildAsynDictFrame(dict: StringKeyDict, subtype: Int, clockRef: Long): ByteArray {
        val dictBytes = dict.serialize()
        return ByteArray(20 + dictBytes.size).apply {
            BinIO.putI32LE(this, 0, size)
            BinIO.putI32LE(this, 4, QuickTimePacketMagic.ASYN)
            BinIO.putI64LE(this, 8, clockRef)
            BinIO.putI32LE(this, 16, subtype)
            System.arraycopy(dictBytes, 0, this, 20, dictBytes.size)
        }
    }
}
