package dev.imirror.receiver.airplay

import dev.imirror.receiver.util.Logger

/**
 * Pure-JVM H.264 SPS (Sequence Parameter Set) parser to extract true video dimensions.
 *
 * AirPlay SDP and initial display hints do not include exact sender frame dimensions
 * (e.g. portrait iPhone vs landscape iPad); the real size lives in the SPS NAL unit.
 */
object H264SpsParser {

    /**
     * Parses raw SPS NAL unit bytes (leading NAL header byte `0x67` / `0x27`, without Annex-B start code).
     * Returns `(width, height)` or null if malformed/unsupported.
     */
    fun parse(sps: ByteArray): Pair<Int, Int>? {
        val raw = stripStartCode(sps)
        try {
            if (raw.size < 4) return null
            val reader = SpsBitReader(raw, startOffset = 1)

            val profileIdc = reader.readBits(8)
            reader.readBits(8)   // constraint flags + 2 reserved zeros
            reader.readBits(8)   // level_idc
            reader.readUe()      // seq_parameter_set_id

            var chromaFormatIdc = 1
            var separateColorPlaneFlag = 0

            val highProfiles = setOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)
            if (profileIdc in highProfiles) {
                chromaFormatIdc = reader.readUe()
                if (chromaFormatIdc == 3) {
                    separateColorPlaneFlag = reader.readBits(1)
                }
                reader.readUe()     // bit_depth_luma_minus8
                reader.readUe()     // bit_depth_chroma_minus8
                reader.readBits(1)  // qpprime_y_zero_transform_bypass_flag
                if (reader.readBits(1) == 1) {
                    val count = if (chromaFormatIdc != 3) 8 else 12
                    repeat(count) {
                        if (reader.readBits(1) == 1) {
                            reader.skipScalingList(if (it < 6) 16 else 64)
                        }
                    }
                }
            }

            reader.readUe()   // log2_max_frame_num_minus4
            val picOrderCntType = reader.readUe()
            when (picOrderCntType) {
                0 -> reader.readUe()
                1 -> {
                    reader.readBits(1)
                    reader.readSe()
                    reader.readSe()
                    repeat(reader.readUe()) { reader.readSe() }
                }
            }

            reader.readUe()
            reader.readBits(1)

            val picWidthInMbsMinus1 = reader.readUe()
            val picHeightInMapUnitsMinus1 = reader.readUe()
            val frameMbsOnlyFlag = reader.readBits(1)
            if (frameMbsOnlyFlag == 0) {
                reader.readBits(1)
            }
            reader.readBits(1)

            var cropLeft = 0
            var cropRight = 0
            var cropTop = 0
            var cropBottom = 0
            if (reader.readBits(1) == 1) {
                cropLeft = reader.readUe()
                cropRight = reader.readUe()
                cropTop = reader.readUe()
                cropBottom = reader.readUe()
            }

            val codedWidth = (picWidthInMbsMinus1 + 1) * 16
            val codedHeight = (picHeightInMapUnitsMinus1 + 1) * 16 * (2 - frameMbsOnlyFlag)

            val chromaArrayType = if (separateColorPlaneFlag == 1) 0 else chromaFormatIdc
            val subWidthC = when (chromaArrayType) {
                0 -> 1
                1, 2 -> 2
                else -> 1
            }
            val subHeightC = when (chromaArrayType) {
                1 -> 2
                else -> 1
            }

            val cropUnitX = if (chromaArrayType == 0) 1 else subWidthC
            val cropUnitY = if (chromaArrayType == 0) (2 - frameMbsOnlyFlag) else subHeightC * (2 - frameMbsOnlyFlag)

            val width = codedWidth - (cropLeft + cropRight) * cropUnitX
            val height = codedHeight - (cropTop + cropBottom) * cropUnitY
            if (width <= 0 || height <= 0) return null

            Logger.d("SPS parsed: ${width}x${height} (profile=$profileIdc)")
            return Pair(width, height)
        } catch (e: Exception) {
            Logger.w("SPS resolution parsing failed: ${e.message} — will use hint dimensions")
            return null
        }
    }

    fun isPlausibleSize(w: Int, h: Int): Boolean = w in 64..8192 && h in 64..8192

    private fun stripStartCode(sps: ByteArray): ByteArray = when {
        sps.size >= 4 && sps[0] == 0.toByte() && sps[1] == 0.toByte() && sps[2] == 0.toByte() && sps[3] == 1.toByte() ->
            sps.copyOfRange(4, sps.size)
        sps.size >= 3 && sps[0] == 0.toByte() && sps[1] == 0.toByte() && sps[2] == 1.toByte() ->
            sps.copyOfRange(3, sps.size)
        else -> sps
    }

    class SpsBitReader(private val data: ByteArray, startOffset: Int) {
        private var bytePos = startOffset
        private var bitPos = 7

        fun readBit(): Int {
            if (bytePos >= data.size) throw IndexOutOfBoundsException("SPS RBSP underflow")
            val bit = (data[bytePos].toInt() ushr bitPos) and 1
            if (--bitPos < 0) {
                bitPos = 7
                bytePos++
            }
            return bit
        }

        fun readBits(n: Int): Int {
            var result = 0
            repeat(n) { result = (result shl 1) or readBit() }
            return result
        }

        fun readUe(): Int {
            var leadingZeros = 0
            while (readBit() == 0) {
                if (++leadingZeros > 31) throw ArithmeticException("ue(v) overflow")
            }
            return if (leadingZeros == 0) 0 else (1 shl leadingZeros) - 1 + readBits(leadingZeros)
        }

        fun readSe(): Int {
            val k = readUe()
            return if (k == 0) 0 else if (k % 2 == 1) (k + 1) / 2 else -(k / 2)
        }

        fun skipScalingList(size: Int) {
            var lastScale = 8
            var nextScale = 8
            repeat(size) {
                if (nextScale != 0) {
                    val deltaScale = readSe()
                    nextScale = (lastScale + deltaScale + 256) % 256
                }
                lastScale = if (nextScale == 0) lastScale else nextScale
            }
        }
    }
}
