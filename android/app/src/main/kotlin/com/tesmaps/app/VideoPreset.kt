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
    );

    companion object {
        val DEFAULT: VideoPreset = P1080_60

        fun fromId(id: String?): VideoPreset =
            entries.firstOrNull { it.id == id } ?: DEFAULT

        fun fromDimensions(width: Int?, height: Int?): VideoPreset {
            if (width == 1280 || height == 720) return P720_60
            return P1080_60
        }
    }
}
