package com.tesmaps.audio

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Generates deterministic 3-second spoken-cadence chime/sweep PCM clips for Phase 0 hardware tests:
 * - Test 3a (WebAudio over WebTransport): 48 kHz interleaved stereo S16LE
 * - Test 3b (BT HFP SCO): 16 kHz mono S16LE
 *
 * Structure (3.0 s nominal):
 *  - 0.00..0.26 s: crisp two-tone attention chime (880 Hz -> 1320 Hz) to detect leading clipping
 *  - 0.30..0.92 s: 3 spoken-cadence formant syllables with 40 ms inter-syllable gaps
 *  - 1.00..2.10 s: smooth logarithmic frequency sweep (panning gently L->R in stereo)
 *  - 2.20..2.86 s: 3 tail marker tones (660 Hz, 880 Hz, 1100 Hz) to detect trailing truncation
 */
object SyntheticAudioGenerator {

    const val SAMPLE_RATE_WEBAUDIO: Int = 48_000
    const val CHANNELS_WEBAUDIO: Int = 2
    const val SAMPLE_RATE_HFP: Int = 16_000
    const val CHANNELS_HFP: Int = 1
    const val DEFAULT_DURATION_MS: Int = 3_000

    private const val PEAK_SCALE: Double = 0.68 * Short.MAX_VALUE

    /**
     * Generates a 48 kHz stereo interleaved PCM clip for Phase 0 Test 3a (WebAudio).
     */
    fun generateWebAudioClip48kStereo(durationMs: Int = DEFAULT_DURATION_MS): ShortArray {
        require(durationMs > 0) { "durationMs must be positive" }
        val frames = ((SAMPLE_RATE_WEBAUDIO.toLong() * durationMs) / 1000L).toInt()
        val out = ShortArray(frames * CHANNELS_WEBAUDIO)
        val durationSec = durationMs / 1000.0
        for (i in 0 until frames) {
            val t = i.toDouble() / SAMPLE_RATE_WEBAUDIO
            val mono = sampleAt(t = t, totalSec = durationSec, isWideband = true)
            // Gentle L->R pan during the sweep (1.0..2.1 s), centered elsewhere
            val pan = if (t in 1.0..2.1) {
                ((t - 1.0) / 1.1).coerceIn(0.0, 1.0)
            } else {
                0.5
            }
            val leftGain = kotlin.math.cos(pan * (PI / 2.0)) * 1.15
            val rightGain = sin(pan * (PI / 2.0)) * 1.15
            out[i * 2] = toPcm16(mono * leftGain)
            out[i * 2 + 1] = toPcm16(mono * rightGain)
        }
        return out
    }

    /**
     * Generates a 16 kHz mono PCM clip for Phase 0 Test 3b (BT HFP SCO).
     */
    fun generateHfpClip16kMono(durationMs: Int = DEFAULT_DURATION_MS): ShortArray {
        require(durationMs > 0) { "durationMs must be positive" }
        val frames = ((SAMPLE_RATE_HFP.toLong() * durationMs) / 1000L).toInt()
        val out = ShortArray(frames)
        val durationSec = durationMs / 1000.0
        for (i in 0 until frames) {
            val t = i.toDouble() / SAMPLE_RATE_HFP
            val mono = sampleAt(t = t, totalSec = durationSec, isWideband = false)
            out[i] = toPcm16(mono)
        }
        return out
    }

    /**
     * Prepends [leadingSilenceMs] milliseconds of zero samples to a 16 kHz mono clip so
     * Bluetooth HFP SCO codec bring-up does not clip the opening syllable/chime.
     */
    fun prependSilence16kMono(samples: ShortArray, leadingSilenceMs: Int): ShortArray {
        val clampedMs = leadingSilenceMs.coerceIn(0, 2_000)
        if (clampedMs == 0) return samples.copyOf()
        val silenceSamples = ((SAMPLE_RATE_HFP.toLong() * clampedMs) / 1000L).toInt()
        val out = ShortArray(silenceSamples + samples.size)
        System.arraycopy(samples, 0, out, silenceSamples, samples.size)
        return out
    }

    /**
     * Converts signed 16-bit PCM samples to little-endian byte order.
     */
    fun toLittleEndianBytes(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = samples[i].toInt()
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s ushr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun sampleAt(t: Double, totalSec: Double, isWideband: Boolean): Double {
        if (t < 0.0 || t >= totalSec) return 0.0
        // Scale time proportionally if caller requests non-3s duration
        val s = if (totalSec == 3.0) t else (t / totalSec) * 3.0

        return when {
            // Segment 1: crisp two-tone attention chime
            s in 0.00..0.12 -> {
                val env = raisedCosineEnv(s, 0.00, 0.12, 0.012)
                env * (0.75 * sin(2.0 * PI * 880.0 * s) + 0.25 * sin(2.0 * PI * 1760.0 * s))
            }
            s in 0.13..0.26 -> {
                val env = raisedCosineEnv(s, 0.13, 0.26, 0.012)
                env * (0.75 * sin(2.0 * PI * 1320.0 * s) + 0.25 * sin(2.0 * PI * 2640.0 * s))
            }
            // Segment 2: 3 spoken-cadence formant bursts ("Turn ... left ... now")
            s in 0.32..0.48 -> formantSyllable(s, 0.32, 0.48, f0 = 185.0, f1 = 520.0, f2 = 1480.0)
            s in 0.52..0.68 -> formantSyllable(s, 0.52, 0.68, f0 = 210.0, f1 = 640.0, f2 = 1750.0)
            s in 0.72..0.92 -> formantSyllable(s, 0.72, 0.92, f0 = 170.0, f1 = 440.0, f2 = 1220.0)
            // Segment 3: logarithmic frequency sweep
            s in 1.00..2.10 -> {
                val localT = s - 1.00
                val dur = 1.10
                val fStart = if (isWideband) 220.0 else 250.0
                val fEnd = if (isWideband) 5200.0 else 3000.0
                val k = ln(fEnd / fStart) / dur
                val phase = 2.0 * PI * fStart * (exp(k * localT) - 1.0) / k
                val env = raisedCosineEnv(s, 1.00, 2.10, 0.04)
                0.78 * env * sin(phase)
            }
            // Segment 4: 3 tail marker tones
            s in 2.20..2.36 -> raisedCosineEnv(s, 2.20, 2.36, 0.015) * sin(2.0 * PI * 660.0 * s)
            s in 2.44..2.60 -> raisedCosineEnv(s, 2.44, 2.60, 0.015) * sin(2.0 * PI * 880.0 * s)
            s in 2.68..2.86 -> raisedCosineEnv(s, 2.68, 2.86, 0.015) * sin(2.0 * PI * 1100.0 * s)
            else -> 0.0
        }
    }

    private fun formantSyllable(
        s: Double,
        start: Double,
        end: Double,
        f0: Double,
        f1: Double,
        f2: Double,
    ): Double {
        val env = raisedCosineEnv(s, start, end, 0.02)
        val raw = 0.45 * sin(2.0 * PI * f0 * s) +
            0.35 * sin(2.0 * PI * f1 * s) +
            0.20 * sin(2.0 * PI * f2 * s)
        return env * raw
    }

    private fun raisedCosineEnv(t: Double, start: Double, end: Double, fadeSec: Double): Double {
        if (t < start || t > end) return 0.0
        val fade = minOf(fadeSec, (end - start) / 2.0)
        return when {
            t < start + fade -> 0.5 * (1.0 - kotlin.math.cos(PI * (t - start) / fade))
            t > end - fade -> 0.5 * (1.0 - kotlin.math.cos(PI * (end - t) / fade))
            else -> 1.0
        }
    }

    private fun toPcm16(normalized: Double): Short {
        val scaled = (normalized * PEAK_SCALE).roundToInt()
        return scaled.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }
}
