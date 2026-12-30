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
    fun readsNoFurtherThanTheFirstSlice() {
        val sei = byteArrayOf(0, 0, 1, 0x06, 5, 1, 0)
        val twoSlices = pFrame + idrOnly
        assertEquals((1 shl 7) or (1 shl 8) or (1 shl 5), AnnexBHelper.leadingNaluTypes(spsPps + idrOnly))
        assertEquals((1 shl 6) or (1 shl 1), AnnexBHelper.leadingNaluTypes(sei + twoSlices))
        assertEquals(1 shl 5, AnnexBHelper.leadingNaluTypes(byteArrayOf(9, 9, 9) + idrOnly, 3))
        assertEquals(0, AnnexBHelper.leadingNaluTypes(ByteArray(40)))
        assertEquals(0, AnnexBHelper.leadingNaluTypes(byteArrayOf(0, 0, 1)))
    }

    @Test
    fun findsEveryStartCodeThatTheFullParserFinds() {
        val random = java.util.Random(1)
        repeat(20_000) {
            val data = ByteArray(random.nextInt(24)) { random.nextInt(4).toByte() }
            val all = AnnexBHelper.findNalus(data).map { it.naluType }
            val firstSlice = all.indexOfFirst { it in 1..5 }
            val leading = if (firstSlice < 0) all else all.take(firstSlice + 1)
            // Type 0 does not count: only one of the two reports an empty unit.
            val expected = leading.fold(0) { bits, type -> bits or (1 shl type) } and 1.inv()
            assertEquals(data.contentToString(), expected, AnnexBHelper.leadingNaluTypes(data) and 1.inv())
        }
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
}
