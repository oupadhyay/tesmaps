package com.tesmaps.net

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnexBHelperTest {

    private val spsPps = byteArrayOf(
        0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0xE0.toByte(), 0x1F,
        0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x38, 0x80.toByte(),
    )

    private val idrOnly = byteArrayOf(
        0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte(), 0x21,
    )

    private val pFrame = byteArrayOf(
        0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x22,
    )

    @Test
    fun parsesAndIdentifiesSpsPpsIdrAndDeltaNalus() {
        assertTrue(AnnexBHelper.containsSpsAndPps(spsPps))
        assertFalse(AnnexBHelper.containsIdr(spsPps))
        assertTrue(AnnexBHelper.containsIdr(idrOnly))
        assertFalse(AnnexBHelper.containsSpsAndPps(idrOnly))
        assertFalse(AnnexBHelper.containsIdr(pFrame))

        val extracted = AnnexBHelper.extractSpsPps(spsPps + idrOnly)
        assertNotNull(extracted)
        assertArrayEquals(spsPps, extracted)
    }

    @Test
    fun prependsSpsPpsToIdrOnlyWhenMissing() {
        val patched = AnnexBHelper.ensureSpsPpsPrepended(idrOnly, spsPps)
        assertArrayEquals(spsPps + idrOnly, patched)
        assertTrue(AnnexBHelper.containsSpsAndPps(patched))
        assertTrue(AnnexBHelper.containsIdr(patched))

        // Should NOT double-prepend if already present.
        val alreadyHasSps = AnnexBHelper.ensureSpsPpsPrepended(patched, spsPps)
        assertEquals(patched.size, alreadyHasSps.size)
        assertArrayEquals(patched, alreadyHasSps)
    }

    @Test
    fun inspectFrameHandlesAllStartCodesAndAccessUnitLayouts() {
        // Empty and short inputs
        assertEquals(0, AnnexBHelper.inspectFrame(ByteArray(0)))
        assertEquals(0, AnnexBHelper.inspectFrame(byteArrayOf(0, 0, 1)))
        assertEquals(0, AnnexBHelper.inspectFrame(byteArrayOf(0, 0, 0, 1)))

        // 3-byte start code IDR
        val idr3 = byteArrayOf(0x00, 0x00, 0x01, 0x65, 0x88.toByte())
        assertEquals(AnnexBHelper.FLAG_IDR, AnnexBHelper.inspectFrame(idr3))
        assertTrue(AnnexBHelper.containsIdr(idr3))
        assertFalse(AnnexBHelper.containsSpsAndPps(idr3))

        // Extra leading zeros before start code (00 00 00 00 01)
        val leadingZeros = byteArrayOf(0x00, 0x00, 0x00, 0x00, 0x01, 0x65, 0x11)
        assertEquals(AnnexBHelper.FLAG_IDR, AnnexBHelper.inspectFrame(leadingZeros))
        assertEquals(1, AnnexBHelper.findNalus(leadingZeros).size)
        assertEquals(AnnexBHelper.NALU_TYPE_IDR, AnnexBHelper.findNalus(leadingZeros)[0].naluType)

        // AUD + SEI + SPS + PPS + IDR (mixed 3-byte and 4-byte start codes)
        val audSeiSpsPpsIdr = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x09, 0x10,
            0x00, 0x00, 0x01, 0x06, 0x05, 0x01, 0xAA.toByte(),
            0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x2A,
            0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C,
            0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x99.toByte(),
        )
        val flags = AnnexBHelper.inspectFrame(audSeiSpsPpsIdr)
        assertEquals(AnnexBHelper.FLAG_SPS or AnnexBHelper.FLAG_PPS or AnnexBHelper.FLAG_IDR, flags)
        assertTrue(AnnexBHelper.containsIdr(audSeiSpsPpsIdr))
        assertTrue(AnnexBHelper.containsSpsAndPps(audSeiSpsPpsIdr))

        // AUD + non-IDR P-slice stops before trailing payload
        val audP = byteArrayOf(
            0x00, 0x00, 0x00, 0x01, 0x09, 0x30,
            0x00, 0x00, 0x00, 0x01, 0x41, 0x9A.toByte(), 0x22,
        )
        assertEquals(0, AnnexBHelper.inspectFrame(audP))
        assertFalse(AnnexBHelper.containsIdr(audP))

        // Non-IDR partition slice types 2, 3, 4
        for (sliceType in listOf(2, 3, 4)) {
            val part = byteArrayOf(0x00, 0x00, 0x01, sliceType.toByte(), 0x55)
            assertEquals(0, AnnexBHelper.inspectFrame(part))
        }

        // Degenerate empty NALU (00 00 01 00 00 01 65)
        val degenerate = byteArrayOf(0x00, 0x00, 0x01, 0x00, 0x00, 0x01, 0x65, 0x11)
        assertEquals(AnnexBHelper.FLAG_IDR, AnnexBHelper.inspectFrame(degenerate))
        val degNalus = AnnexBHelper.findNalus(degenerate)
        assertEquals(1, degNalus.size)
        assertEquals(AnnexBHelper.NALU_TYPE_IDR, degNalus[0].naluType)
    }

    @Test
    fun inspectFrameAndFindNalusRespectOffsetAndLength() {
        val prefix = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0xFF.toByte()) // IDR in prefix
        val middle = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x41, 0x22, 0x33) // P-slice in slice
        val suffix = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte())
        val combined = prefix + middle + suffix

        assertEquals(0, AnnexBHelper.inspectFrame(combined, prefix.size, middle.size))
        assertFalse(AnnexBHelper.containsIdr(combined, prefix.size, middle.size))
        assertEquals(
            AnnexBHelper.FLAG_SPS or AnnexBHelper.FLAG_PPS,
            AnnexBHelper.inspectFrame(combined, prefix.size + middle.size, suffix.size),
        )
        assertTrue(AnnexBHelper.containsSpsAndPps(combined, prefix.size + middle.size, suffix.size))

        val midNalus = AnnexBHelper.findNalus(combined, prefix.size, middle.size)
        assertEquals(1, midNalus.size)
        assertEquals(prefix.size, midNalus[0].startCodeOffset)
        assertEquals(prefix.size + 4, midNalus[0].naluOffset)
        assertEquals(prefix.size + middle.size, midNalus[0].endOffset)
        assertEquals(AnnexBHelper.NALU_TYPE_SLICE_NON_IDR, midNalus[0].naluType)
    }
}
