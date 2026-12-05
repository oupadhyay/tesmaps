package com.tesmaps.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

class AudioMetricsTest {

    @Test
    fun silenceReturnsMinDbfs() {
        val silence = ShortArray(320)
        val level = AudioMetrics.computeLevel(silence)
        assertEquals(AudioMetrics.MIN_DBFS, level.rmsDbfs, 0.001)
        assertEquals(AudioMetrics.MIN_DBFS, level.peakDbfs, 0.001)
        assertEquals(0.0, level.peakNormalized, 0.0001)
    }

    @Test
    fun fullScaleSineMatchesTheoreticalMinus3dbfsRms() {
        val n = 1600
        val sine = ShortArray(n) { i ->
            (sin(2.0 * PI * 1000.0 * i / 16000.0) * 32767.0).roundToInt().toShort()
        }
        val level = AudioMetrics.computeLevel(sine)
        assertEquals(-3.01, level.rmsDbfs, 0.1)
        assertTrue(level.peakDbfs > -0.05)
    }
}
