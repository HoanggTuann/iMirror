package dev.imirror.desktop.usb

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * Low-level CoreMedia binary protocol constants, primitive types, dictionaries, format descriptors,
 * and CMSampleBuffer parsers for Apple's wired QuickTime USB screen-mirroring protocol.
 *
 * All multi-byte headers and numbers are little-endian except ISO 14496-15 `avcC` SPS/PPS lengths
 * and H.264 AVCC NALU lengths inside `sdat`, which are big-endian.
 */
object CoreMediaMagic {
    const val KEY_VALUE_PAIR = 0x6B657976 // 'keyv' -> "vyek"
    const val STRING_KEY = 0x7374726B     // 'strk' -> "krts"
    const val INT_KEY = 0x6964786B        // 'idxk' -> "kxdi"
    const val BOOLEAN_VALUE = 0x62756C76  // 'bulv' -> "vlub"
    const val DICTIONARY = 0x64696374     // 'dict' -> "tcid"
    const val DATA_VALUE = 0x64617476     // 'datv' -> "vtad"
    const val STRING_VALUE = 0x73747276   // 'strv' -> "vrts"
    const val NUMBER_VALUE = 0x6E6D6276   // 'nmbv' -> "vbmn"

    const val FORMAT_DESCRIPTOR = 0x66647363 // 'fdsc' -> "csdf"
    const val MEDIA_TYPE = 0x6D646961        // 'mdia' -> "aidm"
    const val MEDIA_TYPE_VIDEO = 0x76696465  // 'vide' -> "ediv"
    const val MEDIA_TYPE_SOUND = 0x736F756E  // 'soun' -> "nuos"
    const val VIDEO_DIMENSION = 0x7664696D   // 'vdim' -> "midv"
    const val CODEC = 0x636F6463             // 'codc' -> "cdoc"
    const val CODEC_AVC1 = 0x61766331        // 'avc1' -> "1cva"
    const val EXTENSION = 0x6578746E         // 'extn' -> "ntxe"
    const val ASBD = 0x61736264              // 'asbd' -> "dbsa"
    const val AUDIO_LPCM = 0x6C70636D        // 'lpcm'

    const val SBUF = 0x73627566 // 'sbuf' -> "fubs"
    const val OPTS = 0x6F707473 // 'opts' -> "stpo"
    const val STIA = 0x73746961 // 'stia' -> "aits"
    const val SDAT = 0x73646174 // 'sdat' -> "tads"
    const val SATT = 0x73617474 // 'satt' -> "ttas"
    const val SARY = 0x73617279 // 'sary' -> "yras"
    const val SSIZ = 0x7373697A // 'ssiz' -> "ziss"
    const val NSMP = 0x6E736D70 // 'nsmp' -> "pmsn"
}

internal object BinIO {
    fun readU16LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    fun readU16BE(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    fun readI32LE(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    fun readU32LE(b: ByteArray, off: Int): Long = readI32LE(b, off).toLong() and 0xFFFFFFFFL

    fun readU32BE(b: ByteArray, off: Int): Long =
        (((b[off].toLong() and 0xFF) shl 24) or
            ((b[off + 1].toLong() and 0xFF) shl 16) or
            ((b[off + 2].toLong() and 0xFF) shl 8) or
            (b[off + 3].toLong() and 0xFF))

    fun readI64LE(b: ByteArray, off: Int): Long {
        var r = 0L
        for (i in 0 until 8) {
            r = r or ((b[off + i].toLong() and 0xFF) shl (i * 8))
        }
        return r
    }

    fun readF32LE(b: ByteArray, off: Int): Float =
        java.lang.Float.intBitsToFloat(readI32LE(b, off))

    fun readF64LE(b: ByteArray, off: Int): Double =
        java.lang.Double.longBitsToDouble(readI64LE(b, off))

    fun putI32LE(b: ByteArray, off: Int, v: Int) {
        b[off] = (v and 0xFF).toByte()
        b[off + 1] = ((v ushr 8) and 0xFF).toByte()
        b[off + 2] = ((v ushr 16) and 0xFF).toByte()
        b[off + 3] = ((v ushr 24) and 0xFF).toByte()
    }

    fun putI64LE(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) {
            b[off + i] = ((v ushr (i * 8)) and 0xFF).toByte()
        }
    }

    fun putF64LE(b: ByteArray, off: Int, v: Double) =
        putI64LE(b, off, java.lang.Double.doubleToRawLongBits(v))

    fun writeLengthAndMagic(b: ByteArray, off: Int, length: Int, magic: Int) {
        putI32LE(b, off, length)
        putI32LE(b, off + 4, magic)
    }

    fun parseLengthAndMagic(data: ByteArray, offset: Int, end: Int, expectedMagic: Int): Int {
        require(end - offset >= 8) { "Truncated header at offset $offset (avail=${end - offset})" }
        val length = readI32LE(data, offset)
        val magic = readI32LE(data, offset + 4)
        require(length >= 8 && offset + length <= end) {
            "Invalid box length=$length at offset $offset (end=$end)"
        }
        require(magic == expectedMagic) {
            "Unexpected magic 0x${magic.toUInt().toString(16)}, expected 0x${expectedMagic.toUInt().toString(16)}"
        }
        return length
    }
}

data class NsNumber(
    val typeSpecifier: Int,
    val intValue: Long = 0L,
    val longValue: Long = 0L,
    val floatValue: Double = 0.0,
) {
    fun toBytes(): ByteArray = when (typeSpecifier) {
        6 -> ByteArray(9).apply {
            this[0] = 6
            BinIO.putF64LE(this, 1, floatValue)
        }
        4 -> ByteArray(9).apply {
            this[0] = 4
            BinIO.putI64LE(this, 1, longValue)
        }
        3, 5 -> ByteArray(5).apply {
            this[0] = typeSpecifier.toByte()
            BinIO.putI32LE(this, 1, intValue.toInt())
        }
        else -> error("Unsupported NSNumber typeSpecifier=$typeSpecifier")
    }

    companion object {
        fun fromUInt32(value: Long) = NsNumber(typeSpecifier = 3, intValue = value)
        fun fromUInt64(value: Long) = NsNumber(typeSpecifier = 4, longValue = value)
        fun fromFloat64(value: Double) = NsNumber(typeSpecifier = 6, floatValue = value)

        fun parse(data: ByteArray, offset: Int, len: Int): NsNumber {
            require(len >= 1) { "Empty NSNumber payload" }
            return when (val t = data[offset].toInt() and 0xFF) {
                6 -> {
                    require(len == 9) { "NSNumber type 6 must be 9 bytes, got $len" }
                    NsNumber(typeSpecifier = 6, floatValue = BinIO.readF64LE(data, offset + 1))
                }
                4 -> {
                    require(len == 9) { "NSNumber type 4 must be 9 bytes, got $len" }
                    NsNumber(typeSpecifier = 4, longValue = BinIO.readI64LE(data, offset + 1))
                }
                3, 5 -> {
                    require(len == 5) { "NSNumber type $t must be 5 bytes, got $len" }
                    NsNumber(typeSpecifier = t, intValue = BinIO.readU32LE(data, offset + 1))
                }
                else -> error("Unknown NSNumber type $t")
            }
        }
    }
}

data class CMTime(
    val value: Long,
    val timeScale: Int,
    val flags: Int = FLAG_HAS_BEEN_ROUNDED,
    val epoch: Long = 0L,
) {
    fun getTimeForScale(target: CMTime): Double {
        if (timeScale == 0) return 0.0
        val factor = target.timeScale.toUInt().toDouble() / timeScale.toUInt().toDouble()
        return value.toULong().toDouble() * factor
    }

    fun toPresentationTimeUs(): Long {
        if (timeScale == 0) return 0L
        return ((value.toULong().toDouble() / timeScale.toUInt().toDouble()) * 1_000_000.0).toLong()
    }

    fun serializeInto(dest: ByteArray, offset: Int) {
        require(dest.size - offset >= BYTE_SIZE) { "CMTime target buffer too small" }
        BinIO.putI64LE(dest, offset, value)
        BinIO.putI32LE(dest, offset + 8, timeScale)
        BinIO.putI32LE(dest, offset + 12, flags)
        BinIO.putI64LE(dest, offset + 16, epoch)
    }

    companion object {
        const val FLAG_VALID = 0x0
        const val FLAG_HAS_BEEN_ROUNDED = 0x1
        const val BYTE_SIZE = 24

        fun parse(data: ByteArray, offset: Int): CMTime {
            require(data.size - offset >= BYTE_SIZE) { "CMTime payload truncated" }
            return CMTime(
                value = BinIO.readI64LE(data, offset),
                timeScale = BinIO.readI32LE(data, offset + 8),
                flags = BinIO.readI32LE(data, offset + 12),
                epoch = BinIO.readI64LE(data, offset + 16),
            )
        }
    }
}

class CMClock(
    val id: Long,
    val timeScale: Int = NANOSECOND_SCALE,
    private val nanoTimeProvider: () -> Long = { System.nanoTime() }
) {
    private val startNano: Long = nanoTimeProvider()
    private val factor: Double = timeScale.toUInt().toDouble() / NANOSECOND_SCALE.toDouble()

    fun getTime(): CMTime {
        val elapsedNs = (nanoTimeProvider() - startNano).coerceAtLeast(0L)
        val scaled = if (timeScale == NANOSECOND_SCALE) {
            elapsedNs
        } else {
            (factor * elapsedNs.toDouble()).toLong()
        }
        return CMTime(
            value = scaled,
            timeScale = timeScale,
            flags = CMTime.FLAG_HAS_BEEN_ROUNDED,
            epoch = 0L,
        )
    }

    companion object {
        const val NANOSECOND_SCALE = 1_000_000_000

        /**
         * Computes host-to-device clock skew rate (scaled to [startClock2.timeScale]).
         */
        fun calculateSkew(
            startClock1: CMTime,
            endClock1: CMTime,
            startClock2: CMTime,
            endClock2: CMTime,
        ): Double {
            val diff1 = endClock1.value - startClock1.value
            val diff2 = endClock2.value - startClock2.value
            if (diff2 == 0L) {
                return startClock2.timeScale.toUInt().toDouble().takeIf { it > 0.0 } ?: 48000.0
            }
            val diffTime = CMTime(value = diff1, timeScale = startClock1.timeScale)
            val scaledDiff = diffTime.getTimeForScale(startClock2)
            return startClock2.timeScale.toUInt().toDouble() * scaledDiff / diff2.toULong().toDouble()
        }
    }
}

data class AudioStreamBasicDescription(
    val sampleRate: Double,
    val formatId: Int,
    val formatFlags: Int,
    val bytesPerPacket: Int,
    val framesPerPacket: Int,
    val bytesPerFrame: Int,
    val channelsPerFrame: Int,
    val bitsPerChannel: Int,
    val reserved: Int,
) {
    fun serialize56Bytes(): ByteArray {
        val out = ByteArray(56)
        BinIO.putF64LE(out, 0, sampleRate)
        BinIO.putI32LE(out, 8, formatId)
        BinIO.putI32LE(out, 12, formatFlags)
        BinIO.putI32LE(out, 16, bytesPerPacket)
        BinIO.putI32LE(out, 20, framesPerPacket)
        BinIO.putI32LE(out, 24, bytesPerFrame)
        BinIO.putI32LE(out, 28, channelsPerFrame)
        BinIO.putI32LE(out, 32, bitsPerChannel)
        BinIO.putI32LE(out, 36, reserved)
        BinIO.putF64LE(out, 40, sampleRate)
        BinIO.putF64LE(out, 48, sampleRate)
        return out
    }

    companion object {
        fun defaultLpcm48k() = AudioStreamBasicDescription(
            sampleRate = 48000.0,
            formatId = CoreMediaMagic.AUDIO_LPCM,
            formatFlags = 12,
            bytesPerPacket = 4,
            framesPerPacket = 1,
            bytesPerFrame = 4,
            channelsPerFrame = 2,
            bitsPerChannel = 16,
            reserved = 0,
        )

        fun parse(data: ByteArray, offset: Int, len: Int): AudioStreamBasicDescription {
            require(len >= 40) { "ASBD too short: $len bytes" }
            return AudioStreamBasicDescription(
                sampleRate = BinIO.readF64LE(data, offset),
                formatId = BinIO.readI32LE(data, offset + 8),
                formatFlags = BinIO.readI32LE(data, offset + 12),
                bytesPerPacket = BinIO.readI32LE(data, offset + 16),
                framesPerPacket = BinIO.readI32LE(data, offset + 20),
                bytesPerFrame = BinIO.readI32LE(data, offset + 24),
                channelsPerFrame = BinIO.readI32LE(data, offset + 28),
                bitsPerChannel = BinIO.readI32LE(data, offset + 32),
                reserved = BinIO.readI32LE(data, offset + 36),
            )
        }
    }
}

data class StringKeyDict(val entries: List<Pair<String, Any>>) {
    fun get(key: String): Any? = entries.firstOrNull { it.first == key }?.second

    fun serialize(): ByteArray {
        val body = ByteArrayOutputStream()
        for ((k, v) in entries) {
            val keyBytes = k.toByteArray(StandardCharsets.UTF_8)
            val keyLen = keyBytes.size + 8
            val valBytes = serializeDictValue(v)
            val kvLen = 8 + keyLen + valBytes.size

            val hdr = ByteArray(8)
            BinIO.writeLengthAndMagic(hdr, 0, kvLen, CoreMediaMagic.KEY_VALUE_PAIR)
            body.write(hdr)

            val kHdr = ByteArray(8)
            BinIO.writeLengthAndMagic(kHdr, 0, keyLen, CoreMediaMagic.STRING_KEY)
            body.write(kHdr)
            body.write(keyBytes)

            body.write(valBytes)
        }
        val payload = body.toByteArray()
        val out = ByteArray(8 + payload.size)
        BinIO.writeLengthAndMagic(out, 0, out.size, CoreMediaMagic.DICTIONARY)
        System.arraycopy(payload, 0, out, 8, payload.size)
        return out
    }

    companion object {
        fun parse(data: ByteArray, offset: Int, end: Int): StringKeyDict {
            val dictLen = BinIO.parseLengthAndMagic(data, offset, end, CoreMediaMagic.DICTIONARY)
            val dictEnd = offset + dictLen
            var pos = offset + 8
            val list = ArrayList<Pair<String, Any>>()
            while (pos < dictEnd) {
                val kvLen = BinIO.parseLengthAndMagic(data, pos, dictEnd, CoreMediaMagic.KEY_VALUE_PAIR)
                val kvEnd = pos + kvLen
                var inner = pos + 8
                val kLen = BinIO.parseLengthAndMagic(data, inner, kvEnd, CoreMediaMagic.STRING_KEY)
                val key = String(data, inner + 8, kLen - 8, StandardCharsets.UTF_8)
                inner += kLen
                val value = parseDictValue(data, inner, kvEnd)
                list.add(key to value)
                pos = kvEnd
            }
            return StringKeyDict(list)
        }
    }
}

data class IndexKeyDict(val entries: List<Pair<Int, Any>>) {
    fun get(key: Int): Any? = entries.firstOrNull { it.first == key }?.second

    companion object {
        fun parse(data: ByteArray, offset: Int, end: Int, marker: Int = CoreMediaMagic.DICTIONARY): IndexKeyDict {
            val dictLen = BinIO.parseLengthAndMagic(data, offset, end, marker)
            val dictEnd = offset + dictLen
            var pos = offset + 8
            val list = ArrayList<Pair<Int, Any>>()
            while (pos < dictEnd) {
                val kvLen = BinIO.parseLengthAndMagic(data, pos, dictEnd, CoreMediaMagic.KEY_VALUE_PAIR)
                val kvEnd = pos + kvLen
                var inner = pos + 8
                val kLen = BinIO.parseLengthAndMagic(data, inner, kvEnd, CoreMediaMagic.INT_KEY)
                val key = BinIO.readU16LE(data, inner + 8)
                inner += kLen
                val value = parseDictValue(data, inner, kvEnd)
                list.add(key to value)
                pos = kvEnd
            }
            return IndexKeyDict(list)
        }
    }
}

private fun serializeDictValue(value: Any): ByteArray = when (value) {
    is Boolean -> ByteArray(9).apply {
        BinIO.writeLengthAndMagic(this, 0, 9, CoreMediaMagic.BOOLEAN_VALUE)
        this[8] = if (value) 1 else 0
    }
    is NsNumber -> {
        val num = value.toBytes()
        ByteArray(8 + num.size).apply {
            BinIO.writeLengthAndMagic(this, 0, size, CoreMediaMagic.NUMBER_VALUE)
            System.arraycopy(num, 0, this, 8, num.size)
        }
    }
    is String -> {
        val str = value.toByteArray(StandardCharsets.UTF_8)
        ByteArray(8 + str.size).apply {
            BinIO.writeLengthAndMagic(this, 0, size, CoreMediaMagic.STRING_VALUE)
            System.arraycopy(str, 0, this, 8, str.size)
        }
    }
    is ByteArray -> ByteArray(8 + value.size).apply {
        BinIO.writeLengthAndMagic(this, 0, size, CoreMediaMagic.DATA_VALUE)
        System.arraycopy(value, 0, this, 8, value.size)
    }
    is StringKeyDict -> value.serialize()
    else -> error("Unsupported dict value type: ${value::class.java.name}")
}

private fun parseDictValue(data: ByteArray, offset: Int, end: Int): Any {
    require(end - offset >= 8) { "Truncated dict value at $offset" }
    val len = BinIO.readI32LE(data, offset)
    require(len >= 8 && offset + len <= end) { "Invalid dict value len=$len at $offset (end=$end)" }
    val valEnd = offset + len
    return when (BinIO.readI32LE(data, offset + 4)) {
        CoreMediaMagic.STRING_VALUE -> String(data, offset + 8, len - 8, StandardCharsets.UTF_8)
        CoreMediaMagic.DATA_VALUE -> data.copyOfRange(offset + 8, valEnd)
        CoreMediaMagic.BOOLEAN_VALUE -> len > 8 && data[offset + 8].toInt() == 1
        CoreMediaMagic.NUMBER_VALUE -> NsNumber.parse(data, offset + 8, len - 8)
        CoreMediaMagic.FORMAT_DESCRIPTOR -> FormatDescriptor.parse(data, offset, valEnd)
        CoreMediaMagic.DICTIONARY -> runCatching {
            StringKeyDict.parse(data, offset, valEnd)
        }.getOrElse {
            IndexKeyDict.parse(data, offset, valEnd)
        }
        else -> {
            // Preserve unknown dictionary tags cleanly for forward compatibility across iOS updates.
            data.copyOfRange(offset + 8, valEnd)
        }
    }
}

data class FormatDescriptor(
    val mediaType: Int,
    val width: Int = 0,
    val height: Int = 0,
    val codec: Int = 0,
    val spsList: List<ByteArray> = emptyList(),
    val ppsList: List<ByteArray> = emptyList(),
    val extensions: IndexKeyDict = IndexKeyDict(emptyList()),
    val asbd: AudioStreamBasicDescription? = null,
) {
    fun spsAnnexB(): ByteArray = concatAnnexB(spsList)
    fun ppsAnnexB(): ByteArray = concatAnnexB(ppsList)

    companion object {
        private val ANNEX_B_START_CODE = byteArrayOf(0x00, 0x00, 0x00, 0x01)

        fun concatAnnexB(nalus: List<ByteArray>): ByteArray {
            if (nalus.isEmpty()) return ByteArray(0)
            val out = ByteArrayOutputStream()
            for (n in nalus) {
                if (n.isNotEmpty()) {
                    out.write(ANNEX_B_START_CODE)
                    out.write(n)
                }
            }
            return out.toByteArray()
        }

        fun parse(data: ByteArray, offset: Int, end: Int): FormatDescriptor {
            val fdscLen = BinIO.parseLengthAndMagic(data, offset, end, CoreMediaMagic.FORMAT_DESCRIPTOR)
            val fdscEnd = offset + fdscLen
            var pos = offset + 8

            val mdiaLen = BinIO.parseLengthAndMagic(data, pos, fdscEnd, CoreMediaMagic.MEDIA_TYPE)
            require(mdiaLen == 12) { "Invalid mdia len $mdiaLen" }
            val mediaType = BinIO.readI32LE(data, pos + 8)
            pos += mdiaLen

            if (mediaType == CoreMediaMagic.MEDIA_TYPE_SOUND) {
                val asbdLen = BinIO.parseLengthAndMagic(data, pos, fdscEnd, CoreMediaMagic.ASBD)
                val asbd = AudioStreamBasicDescription.parse(data, pos + 8, asbdLen - 8)
                return FormatDescriptor(mediaType = mediaType, asbd = asbd)
            }

            val vdimLen = BinIO.parseLengthAndMagic(data, pos, fdscEnd, CoreMediaMagic.VIDEO_DIMENSION)
            require(vdimLen == 16) { "Invalid vdim len $vdimLen" }
            val width = BinIO.readI32LE(data, pos + 8)
            val height = BinIO.readI32LE(data, pos + 12)
            pos += vdimLen

            val codcLen = BinIO.parseLengthAndMagic(data, pos, fdscEnd, CoreMediaMagic.CODEC)
            require(codcLen == 12) { "Invalid codc len $codcLen" }
            val codec = BinIO.readI32LE(data, pos + 8)
            pos += codcLen

            val extn = if (pos < fdscEnd) {
                IndexKeyDict.parse(data, pos, fdscEnd, CoreMediaMagic.EXTENSION)
            } else {
                IndexKeyDict(emptyList())
            }
            val (sps, pps) = extractAvcCSpsPps(extn)
            return FormatDescriptor(
                mediaType = mediaType,
                width = width,
                height = height,
                codec = codec,
                spsList = sps,
                ppsList = pps,
                extensions = extn,
            )
        }

        /**
         * Extracts SPS and PPS NALUs from ISO 14496-15 `avcC` record stored in `extn[49][105]`.
         */
        fun extractAvcCSpsPps(extensions: IndexKeyDict): Pair<List<ByteArray>, List<ByteArray>> {
            val nested = extensions.get(49) as? IndexKeyDict ?: return emptyList<ByteArray>() to emptyList()
            val avcC = nested.get(105) as? ByteArray ?: return emptyList<ByteArray>() to emptyList()
            return parseAvcCRecord(avcC)
        }

        fun parseAvcCRecord(avcC: ByteArray): Pair<List<ByteArray>, List<ByteArray>> {
            if (avcC.size < 7) return emptyList<ByteArray>() to emptyList()
            var pos = 5
            val numSps = avcC[pos++].toInt() and 0x1F
            val spsList = ArrayList<ByteArray>(numSps.coerceAtLeast(1))
            repeat(numSps) {
                if (pos + 2 > avcC.size) return spsList to emptyList()
                val spsLen = BinIO.readU16BE(avcC, pos)
                pos += 2
                if (pos + spsLen > avcC.size) return spsList to emptyList()
                spsList.add(avcC.copyOfRange(pos, pos + spsLen))
                pos += spsLen
            }
            if (pos >= avcC.size) return spsList to emptyList()
            val numPps = avcC[pos++].toInt() and 0xFF
            val ppsList = ArrayList<ByteArray>(numPps.coerceAtLeast(1))
            repeat(numPps) {
                if (pos + 2 > avcC.size) return spsList to ppsList
                val ppsLen = BinIO.readU16BE(avcC, pos)
                pos += 2
                if (pos + ppsLen > avcC.size) return spsList to ppsList
                ppsList.add(avcC.copyOfRange(pos, pos + ppsLen))
                pos += ppsLen
            }
            return spsList to ppsList
        }
    }
}

data class CMSampleTimingInfo(
    val duration: CMTime,
    val presentationTimeStamp: CMTime,
    val decodeTimeStamp: CMTime,
)

data class CMSampleBuffer(
    val mediaType: Int,
    val outputPresentationTimestamp: CMTime = CMTime(0L, 1, CMTime.FLAG_VALID, 0L),
    val formatDescription: FormatDescriptor? = null,
    val numSamples: Int = 0,
    val sampleTimingInfo: List<CMSampleTimingInfo> = emptyList(),
    val sampleData: ByteArray? = null,
    val sampleSizes: List<Int> = emptyList(),
    val attachments: IndexKeyDict = IndexKeyDict(emptyList()),
    val sary: IndexKeyDict = IndexKeyDict(emptyList()),
) {
    /**
     * Converts AVCC-framed H.264 NAL units (`[4B BE length][NALU]...`) inside [sampleData]
     * into individual Annex-B byte arrays (`[00 00 00 01][NALU]`) ready for FFmpeg decoding.
     */
    fun extractAnnexBNalUnits(): List<ByteArray> {
        val raw = sampleData ?: return emptyList()
        val nalus = ArrayList<ByteArray>()
        var pos = 0
        while (pos + 4 <= raw.size) {
            val len = BinIO.readU32BE(raw, pos).toInt()
            pos += 4
            if (len <= 0 || pos + len > raw.size) break
            val annexB = ByteArray(4 + len)
            annexB[0] = 0x00
            annexB[1] = 0x00
            annexB[2] = 0x00
            annexB[3] = 0x01
            System.arraycopy(raw, pos, annexB, 4, len)
            nalus.add(annexB)
            pos += len
        }
        return nalus
    }

    companion object {
        private const val TIMING_INFO_BYTE_SIZE = 3 * CMTime.BYTE_SIZE

        fun parse(data: ByteArray, offset: Int, end: Int, mediaType: Int): CMSampleBuffer {
            val sbufLen = BinIO.parseLengthAndMagic(data, offset, end, CoreMediaMagic.SBUF)
            val sbufEnd = offset + sbufLen
            var pos = offset + 8

            var opts = CMTime(0L, 1, CMTime.FLAG_VALID, 0L)
            var fdsc: FormatDescriptor? = null
            var nsmp = 0
            var timings: List<CMSampleTimingInfo> = emptyList()
            var sdat: ByteArray? = null
            var sizes: List<Int> = emptyList()
            var satt = IndexKeyDict(emptyList())
            var sary = IndexKeyDict(emptyList())

            while (pos + 8 <= sbufEnd) {
                val boxLen = BinIO.readI32LE(data, pos)
                val boxMagic = BinIO.readI32LE(data, pos + 4)
                if (boxLen < 8 || pos + boxLen > sbufEnd) break
                val boxEnd = pos + boxLen

                when (boxMagic) {
                    CoreMediaMagic.OPTS -> {
                        if (boxLen >= 8 + CMTime.BYTE_SIZE) {
                            opts = CMTime.parse(data, pos + 8)
                        }
                    }
                    CoreMediaMagic.STIA -> {
                        val payloadLen = boxLen - 8
                        val count = payloadLen / TIMING_INFO_BYTE_SIZE
                        val list = ArrayList<CMSampleTimingInfo>(count)
                        for (i in 0 until count) {
                            val base = pos + 8 + i * TIMING_INFO_BYTE_SIZE
                            list.add(
                                CMSampleTimingInfo(
                                    duration = CMTime.parse(data, base),
                                    presentationTimeStamp = CMTime.parse(data, base + CMTime.BYTE_SIZE),
                                    decodeTimeStamp = CMTime.parse(data, base + 2 * CMTime.BYTE_SIZE),
                                )
                            )
                        }
                        timings = list
                    }
                    CoreMediaMagic.SDAT -> {
                        sdat = data.copyOfRange(pos + 8, boxEnd)
                    }
                    CoreMediaMagic.NSMP -> {
                        if (boxLen >= 12) {
                            nsmp = BinIO.readI32LE(data, pos + 8)
                        }
                    }
                    CoreMediaMagic.SSIZ -> {
                        val payloadLen = boxLen - 8
                        val count = payloadLen / 4
                        val list = ArrayList<Int>(count)
                        for (i in 0 until count) {
                            list.add(BinIO.readI32LE(data, pos + 8 + i * 4))
                        }
                        sizes = list
                    }
                    CoreMediaMagic.FORMAT_DESCRIPTOR -> {
                        fdsc = FormatDescriptor.parse(data, pos, boxEnd)
                    }
                    CoreMediaMagic.SATT -> {
                        satt = IndexKeyDict.parse(data, pos, boxEnd, CoreMediaMagic.SATT)
                    }
                    CoreMediaMagic.SARY -> {
                        if (boxLen > 8) {
                            sary = IndexKeyDict.parse(data, pos + 8, boxEnd, CoreMediaMagic.DICTIONARY)
                        }
                    }
                    else -> {
                        // Ignore unknown future CoreMedia sub-boxes rather than failing the frame.
                    }
                }
                pos = boxEnd
            }

            return CMSampleBuffer(
                mediaType = mediaType,
                outputPresentationTimestamp = opts,
                formatDescription = fdsc,
                numSamples = nsmp,
                sampleTimingInfo = timings,
                sampleData = sdat,
                sampleSizes = sizes,
                attachments = satt,
                sary = sary,
            )
        }
    }
}
