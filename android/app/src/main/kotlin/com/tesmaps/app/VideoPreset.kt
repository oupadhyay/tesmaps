package com.tesmaps.app

enum class VideoPreset(
    val id: String,
    val label: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val bitrateBps: Int,
) {
    P1080_60(
        id = "1080p60",
        label = "1080p60",
        width = 1920,
        height = 1080,
        fps = 60,
        bitrateBps = 8_000_000,
    ),
    P720_60(
        id = "720p60",
        label = "720p60",
        width = 1280,
        height = 720,
        fps = 60,
        bitrateBps = 4_500_000,
    ),
    P720_30(
        id = "720p30",
        label = "720p30",
        width = 1280,
        height = 720,
        fps = 30,
        bitrateBps = 2_500_000,
    );

    /** Raw pixel throughput (pixels/second), used by [ThermalGovernor] to order presets. */
    val pixelRatePerSec: Long get() = width.toLong() * height * fps

    /** Next cooler preset down the ladder, or null if already at the coolest preset. */
    fun stepDown(): VideoPreset? = when (this) {
        P1080_60 -> P720_60
        P720_60 -> P720_30
        P720_30 -> null
    }

    /** Next higher preset up the ladder, or null if already at the highest preset. */
    fun stepUp(): VideoPreset? = when (this) {
        P720_30 -> P720_60
        P720_60 -> P1080_60
        P1080_60 -> null
    }

    companion object {
        val DEFAULT: VideoPreset = P1080_60

        fun fromId(id: String?): VideoPreset =
            entries.firstOrNull { it.id == id } ?: DEFAULT

        fun fromDimensions(width: Int?, height: Int?, fps: Int? = null): VideoPreset {
            if (width == 1280 || height == 720) {
                return if (fps != null && fps <= 30) P720_30 else P720_60
            }
            return P1080_60
        }
    }
}
