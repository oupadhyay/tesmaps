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
}
