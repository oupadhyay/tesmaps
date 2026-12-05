package com.tesmaps.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SyntheticAudioGeneratorTest {

    @Test
    fun generatesExpected48kStereoClipDimensionsAndDynamics() {
        val samples = SyntheticAudioGenerator.generateWebAudioClip48kStereo(durationMs = 3_000)
        assertEquals(48_000 * 3 * 2, samples.size)

        val level = AudioMetrics.computeLevel(samples)
        assertTrue("Expected audible RMS > -30 dBFS, got ${level.rmsDbfs}", level.rmsDbfs > -30.0)
        assertTrue("Expected no clipping (< -0.5 dBFS), got ${level.peakDbfs}", level.peakDbfs < -0.5)
    }

    @Test
    fun generatesExpected16kMonoClipAndPrependsSilenceAccurately() {
        val clip = SyntheticAudioGenerator.generateHfpClip16kMono(durationMs = 3_000)
        assertEquals(16_000 * 3, clip.size)

        val padded = SyntheticAudioGenerator.prependSilence16kMono(clip, leadingSilenceMs = 400)
        val expectedSilence = (16_000 * 400) / 1000 // 6400 samples
        assertEquals(expectedSilence + clip.size, padded.size)
        for (i in 0 until expectedSilence) {
            assertEquals("Leading silence sample $i must be 0", 0.toShort(), padded[i])
        }
        // Check that audio begins after the silence window
        var nonZeroAfterPadding = 0
        for (i in expectedSilence until (expectedSilence + 2000)) {
            if (abs(padded[i].toInt()) > 100) nonZeroAfterPadding++
        }
        assertTrue("Expected chime signal immediately after silence padding", nonZeroAfterPadding > 200)
    }

    @Test
    fun littleEndianByteConversionIsExact() {
        val input = shortArrayOf(0x0102, -1, Short.MIN_VALUE)
        val bytes = SyntheticAudioGenerator.toLittleEndianBytes(input)
        assertEquals(6, bytes.size)
        assertEquals(0x02, bytes[0].toInt() and 0xFF)
        assertEquals(0x01, bytes[1].toInt() and 0xFF)
        assertEquals(0xFF, bytes[2].toInt() and 0xFF)
        assertEquals(0xFF, bytes[3].toInt() and 0xFF)
        assertEquals(0x00, bytes[4].toInt() and 0xFF)
        assertEquals(0x80, bytes[5].toInt() and 0xFF)
    }
}
