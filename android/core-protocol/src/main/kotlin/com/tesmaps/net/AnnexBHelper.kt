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

    /** Bitmask flags returned by [inspectFrame]. */
    const val FLAG_IDR: Int = 1 shl 0
    const val FLAG_SPS: Int = 1 shl 1
    const val FLAG_PPS: Int = 1 shl 2

    data class NaluSlice(
        val startCodeOffset: Int,
        val naluOffset: Int,
        val endOffset: Int,
        val naluType: Int,
    )

    /**
     * Zero-allocation inspection of a **single** H.264 Annex-B access unit returning a bitmask of
     * [FLAG_IDR], [FLAG_SPS], and [FLAG_PPS].
     *
     * Per ITU-T H.264 §7.4.1.2.3, non-VCL parameter NALUs (AUD/SPS/PPS/SEI) precede the primary
     * coded picture's VCL slice NALUs (types 1..5), and all slices of a single access unit share
     * IDR vs non-IDR picture type. Scanning stops immediately at the first VCL slice NALU (types
     * 1..5); callers inspecting multi-access-unit buffers should use [findNalus].
     */
    fun inspectFrame(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Int {
        val end = offset + length
        if (offset < 0 || length < 4 || end > data.size) return 0
        var flags = 0
        var i = offset
        val limit = end - 3
        while (i < limit) {
            val b2 = data[i + 2].toInt()
            if (b2 == 1) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    val naluByte = data[i + 3].toInt()
                    val naluType = naluByte and 0x1F
                    if (naluType in 1..5) {
                        if (naluType == NALU_TYPE_IDR) flags = flags or FLAG_IDR
                        return flags
                    }
                    if (naluType == NALU_TYPE_SPS) {
                        flags = flags or FLAG_SPS
                    } else if (naluType == NALU_TYPE_PPS) {
                        flags = flags or FLAG_PPS
                    }
                    // Advance past the NALU header unless it is 0x00 (could start a degenerate 00 00 01).
                    i += if (naluByte != 0) 4 else 3
                } else {
                    i += 3
                }
            } else if (b2 == 0) {
                i += if (data[i + 1] == 0.toByte()) 1 else 2
            } else {
                i += 3
            }
        }
        return flags
    }

    /**
     * Parses all Annex-B NAL units present in [data].
     */
    fun findNalus(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): List<NaluSlice> {
        val end = offset + length
        if (offset < 0 || length < 4 || end > data.size) return emptyList()
        var result: ArrayList<NaluSlice>? = null
        var prevScOff = -1
        var prevNaluOff = -1
        var searchStart = offset
        var i = offset
        val limit = end - 3
        while (i < limit) {
            val b2 = data[i + 2].toInt()
            if (b2 == 1) {
                if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                    val scOff = if (i > searchStart && data[i - 1] == 0.toByte()) i - 1 else i
                    val naluOff = i + 3
                    if (prevNaluOff >= 0 && prevNaluOff < scOff) {
                        val list = result ?: ArrayList<NaluSlice>(4).also { result = it }
                        list.add(NaluSlice(prevScOff, prevNaluOff, scOff, data[prevNaluOff].toInt() and 0x1F))
                    }
                    prevScOff = scOff
                    prevNaluOff = naluOff
                    searchStart = naluOff
                    i = naluOff
                } else {
                    i += 3
                }
            } else if (b2 == 0) {
                i += if (data[i + 1] == 0.toByte()) 1 else 2
            } else {
                i += 3
            }
        }
        if (prevNaluOff >= 0 && prevNaluOff < end) {
            val list = result ?: ArrayList<NaluSlice>(2).also { result = it }
            list.add(NaluSlice(prevScOff, prevNaluOff, end, data[prevNaluOff].toInt() and 0x1F))
        }
        return result ?: emptyList()
    }

    /**
     * Returns true if this single Annex-B access unit contains both SPS (type 7) and PPS (type 8)
     * before its first VCL slice NALU (types 1..5), per ITU-T H.264 §7.4.1.2.3.
     */
    fun containsSpsAndPps(data: ByteArray): Boolean =
        (inspectFrame(data, 0, data.size) and (FLAG_SPS or FLAG_PPS)) == (FLAG_SPS or FLAG_PPS)

    /**
     * Slice overload of [containsSpsAndPps]; inspects a single Annex-B access unit in
     * `[offset, offset + length)` stopping at the first VCL slice NALU (types 1..5).
     */
    fun containsSpsAndPps(data: ByteArray, offset: Int, length: Int): Boolean =
        (inspectFrame(data, offset, length) and (FLAG_SPS or FLAG_PPS)) == (FLAG_SPS or FLAG_PPS)

    /**
     * Returns true if this single Annex-B access unit is an IDR keyframe (first VCL slice NALU
     * is type 5), stopping at the first VCL slice NALU (types 1..5) per ITU-T H.264 §7.4.1.2.3.
     */
    fun containsIdr(data: ByteArray): Boolean =
        (inspectFrame(data, 0, data.size) and FLAG_IDR) != 0

    /**
     * Slice overload of [containsIdr]; inspects a single Annex-B access unit in
     * `[offset, offset + length)` stopping at the first VCL slice NALU (types 1..5).
     */
    fun containsIdr(data: ByteArray, offset: Int, length: Int): Boolean =
        (inspectFrame(data, offset, length) and FLAG_IDR) != 0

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
