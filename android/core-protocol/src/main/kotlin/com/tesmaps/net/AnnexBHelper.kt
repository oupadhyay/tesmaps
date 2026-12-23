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
        var hasSps = false
        var hasPps = false
        for (nalu in findNalus(data)) {
            if (nalu.naluType == NALU_TYPE_SPS) hasSps = true
            if (nalu.naluType == NALU_TYPE_PPS) hasPps = true
            if (hasSps && hasPps) return true
        }
        return false
    }

    fun containsIdr(data: ByteArray): Boolean {
        return findNalus(data).any { it.naluType == NALU_TYPE_IDR }
    }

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
