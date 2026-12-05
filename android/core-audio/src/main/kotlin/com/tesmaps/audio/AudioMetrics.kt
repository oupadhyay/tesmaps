package com.tesmaps.audio

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Pure PCM level metering helpers for mic probe and synthetic audio verification.
 */
object AudioMetrics {
    const val MIN_DBFS: Double = -96.0
    private const val FULL_SCALE: Double = 32768.0

    data class LevelSample(
        val rmsDbfs: Double,
        val peakDbfs: Double,
        val peakNormalized: Double,
    )

    fun computeLevel(samples: ShortArray, count: Int = samples.size): LevelSample {
        if (count <= 0 || samples.isEmpty()) {
            return LevelSample(MIN_DBFS, MIN_DBFS, 0.0)
        }
        val n = minOf(count, samples.size)
        var sumSq = 0.0
        var maxAbs = 0
        for (i in 0 until n) {
            val s = samples[i].toInt()
            val absVal = if (s == Short.MIN_VALUE.toInt()) 32768 else abs(s)
            if (absVal > maxAbs) maxAbs = absVal
            val norm = s / FULL_SCALE
            sumSq += norm * norm
        }
        val rmsNorm = sqrt(sumSq / n)
        val peakNorm = (maxAbs / FULL_SCALE).coerceIn(0.0, 1.0)
        val rmsDbfs = amplitudeToDbfs(rmsNorm)
        val peakDbfs = amplitudeToDbfs(peakNorm)
        return LevelSample(
            rmsDbfs = rmsDbfs,
            peakDbfs = peakDbfs,
            peakNormalized = peakNorm,
        )
    }

    fun amplitudeToDbfs(normalizedAmplitude: Double): Double {
        if (normalizedAmplitude <= 1e-6) return MIN_DBFS
        val db = 20.0 * log10(normalizedAmplitude)
        return db.coerceIn(MIN_DBFS, 0.0)
    }
}
