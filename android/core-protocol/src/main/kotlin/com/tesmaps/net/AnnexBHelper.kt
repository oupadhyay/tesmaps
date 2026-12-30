package com.tesmaps.net

/**
 * Utility helpers for inspecting and assembling H.264 Annex-B byte streams
 * (3-byte `00 00 01` and 4-byte `00 00 00 01` start codes).
 */
object AnnexBHelper {
    const val NALU_TYPE_SLICE_NON_IDR: Int = 1
    const val NALU_TYPE_IDR: Int = 5
    const val NALU_TYPE_SEI: Int = 6
    const val NALU_TYPE_SPS: Int = 7
    const val NALU_TYPE_PPS: Int = 8
    const val NALU_TYPE_AUD: Int = 9

    data class NaluSlice(
        val startCodeOffset: Int,
        val naluOffset: Int,
        val endOffset: Int,
        val naluType: Int,
    )

    /**
     * The types of the NAL units up to and with the first slice, as bits: bit n stands for type n. Whether a frame is
     * a keyframe and brings SPS and PPS is known by then, so this never reads the picture itself.
     */
    fun leadingNaluTypes(data: ByteArray, offset: Int = 0): Int {
        var types = 0
        var i = offset
        while (i + 3 < data.size) {
            if (data[i + 2] > 1) {
                i += 3 // Neither this byte nor the two before it can begin a start code.
            } else if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                val type = data[i + 3].toInt() and 0x1F
                types = types or (1 shl type)
                if (type in NALU_TYPE_SLICE_NON_IDR..NALU_TYPE_IDR) return types
                i += 3
            } else {
                i++
            }
        }
        return types
    }

    fun hasNaluType(types: Int, type: Int): Boolean = types and (1 shl type) != 0

    /**
     * Parses all Annex-B NAL units present in [data].
     */
    fun findNalus(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): List<NaluSlice> {
        val end = offset + length
        val starts = ArrayList<Pair<Int, Int>>() // (startCodeOffset, naluOffset)
        var i = offset
        while (i + 3 < end) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) {
                    starts.add(i to (i + 3))
                    i += 3
                    continue
                } else if (i + 4 < end && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) {
                    starts.add(i to (i + 4))
                    i += 4
                    continue
                }
            }
            i++
        }
        if (starts.isEmpty()) return emptyList()
        val result = ArrayList<NaluSlice>(starts.size)
        for (idx in starts.indices) {
            val (scOff, naluOff) = starts[idx]
            val sliceEnd = if (idx + 1 < starts.size) starts[idx + 1].first else end
            if (naluOff < sliceEnd) {
                val naluType = data[naluOff].toInt() and 0x1F
                result.add(NaluSlice(scOff, naluOff, sliceEnd, naluType))
            }
        }
        return result
    }

    fun containsSpsAndPps(data: ByteArray): Boolean {
        val types = leadingNaluTypes(data)
        return hasNaluType(types, NALU_TYPE_SPS) && hasNaluType(types, NALU_TYPE_PPS)
    }

    fun containsIdr(data: ByteArray): Boolean = hasNaluType(leadingNaluTypes(data), NALU_TYPE_IDR)

    /**
     * Extracts SPS (type 7) and PPS (type 8) NALUs (with their start codes) concatenated in order.
     * Returns null if neither is present.
     */
    fun extractSpsPps(data: ByteArray): ByteArray? {
        val matching = findNalus(data).filter {
            it.naluType == NALU_TYPE_SPS || it.naluType == NALU_TYPE_PPS
        }
        if (matching.isEmpty()) return null
        val totalSize = matching.sumOf { it.endOffset - it.startCodeOffset }
        val out = ByteArray(totalSize)
        var cursor = 0
        for (nalu in matching) {
            val len = nalu.endOffset - nalu.startCodeOffset
            System.arraycopy(data, nalu.startCodeOffset, out, cursor, len)
            cursor += len
        }
        return out
    }

    /**
     * Ensures [frameData] starts with SPS+PPS when sending an IDR keyframe so WebCodecs
     * VideoDecoder can initialize or recover mid-stream without requiring an out-of-band description.
     */
    fun ensureSpsPpsPrepended(frameData: ByteArray, cachedSpsPps: ByteArray?): ByteArray {
        if (cachedSpsPps == null || cachedSpsPps.isEmpty()) return frameData
        if (containsSpsAndPps(frameData)) return frameData
        val combined = ByteArray(cachedSpsPps.size + frameData.size)
        System.arraycopy(cachedSpsPps, 0, combined, 0, cachedSpsPps.size)
        System.arraycopy(frameData, 0, combined, cachedSpsPps.size, frameData.size)
        return combined
    }
}
