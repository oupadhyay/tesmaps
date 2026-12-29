package com.tesmaps.aap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AapVideoConfigTest {
    private fun fit(width: Int, height: Int, lines: Int = 1080) = AapVideoConfig.fit(lines, 60, width, height)

    @Test
    fun keepsTheFullVideoOnAWideScreen() {
        assertEquals(AapVideoConfig(AapResolution.P1080, 60, 200, 1920, 1080), fit(1920, 1080))
        assertEquals(AapVideoConfig(AapResolution.P720, 60, 200, 1280, 720), fit(1920, 1080, lines = 720))
    }

    @Test
    fun usesTheFullHeightNextToTheCarControls() =
        assertEquals(AapVideoConfig(AapResolution.P1080, 60, 200, 1296, 1080), fit(1200, 1000))

    @Test
    fun turnsTheVideoForATallScreen() {
        val tall = fit(800, 1200)
        assertEquals(AapResolution.P1080_PORTRAIT, tall.resolution)
        assertEquals(1080 to 1620, tall.width to tall.height)
    }

    @Test
    fun fitsEveryShapeWithEvenMarginsAndRoomForTheKeyboard() {
        for (lines in listOf(720, 1080)) for (percent in 40..300) {
            val config = fit(percent * 10, 1000, lines)
            val label = "$percent% at $lines: $config"
            assertTrue(label, config.width <= config.resolution.width && config.height <= config.resolution.height)
            assertTrue(label, config.width == config.resolution.width || config.height == config.resolution.height)
            assertEquals(label, 0, (config.resolution.width - config.width) % 4 + (config.resolution.height - config.height) % 4)
            assertEquals(label, percent / 100.0, config.width.toDouble() / config.height, percent / 100.0 * 0.01)
            val portrait = config.resolution.height > config.resolution.width
            assertTrue(label, config.width * 160 / config.density >= if (portrait) 768 else 800)
            assertTrue(label, config.height * 160 / config.density >= if (portrait) 1006 else 432)
        }
    }
}
