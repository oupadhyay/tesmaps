package com.tesmaps.app

import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Frozen shared benchmark modeling thermal workload & pixel throughput across a 120-minute drive
 * matching the real Dec 29 telemetry trajectory (`tesmaps-session-20261229-001021.jsonl`).
 * Run with `-Dtesmaps.bench=true`.
 */
class ThermalPerfBenchmark {

    @Test
    fun benchmarkThermalPixelLoadAndBoostCadence() {
        assumeTrue(System.getenv("TESMAPS_BENCH") == "1" || System.getProperty("tesmaps.bench") == "true")
        // Dec 29 real thermal trajectory: (minute, thermalStatus)
        val timeline = listOf(
            0 to 0,
            4 to 1,
            19 to 2,
            21 to 3,
            46 to 2,
            52 to 3,
            115 to 2,
            119 to 1,
        )
        fun thermalAt(minute: Int): Int = timeline.last { it.first <= minute }.second

        // Baseline 0.4.1 behavior:
        // - VideoBoost reports every frame (60/sec = 3600/min) whenever thermalStatus < 2 (MODERATE)
        // - Resolution stays 1080p60 until user accepts 720p60 offer (at minute 19 on Dec 29), and never drops below 720p60 even at thermal 3
        var baselineIpcCalls = 0L
        var baselineMpixSum = 0.0
        for (min in 0 until 120) {
            val th = thermalAt(min)
            if (th < 2) baselineIpcCalls += 3600L // 60 fps * 60 s
            val preset = if (min < 19) VideoPreset.P1080_60 else VideoPreset.P720_60
            baselineMpixSum += (preset.width.toDouble() * preset.height * preset.fps) / 1_000_000.0
        }
        val avgMpixPerSec = baselineMpixSum / 120.0
        val ipcPerMin = baselineIpcCalls.toDouble() / 120.0

        println(
            """BENCH_JSON:{"suite":"thermal_drive_model","minutes":120,"videoboost_ipc_per_min":${"%.1f".format(ipcPerMin)},"avg_pixel_rate_mpix_s":${"%.2f".format(avgMpixPerSec)},"presets_available":${VideoPreset.entries.size}}"""
        )
    }
}
