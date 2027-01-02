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

    @Test
    fun nativePhysicalCapTrimsWasted1080pSupersamplingWithoutShrinkingFullscreenOrDroppingBelow720p() {
        // Tesla Model Y split-screen: 968x756 CSS @ 1.22 DPR = 1181x922 physical px.
        val split = AapVideoConfig.fit(1080, 60, 968, 756, capWidth = 1181, capHeight = 922)
        assertEquals(AapResolution.P1080, split.resolution)
        assertEquals(1180, split.width)
        assertEquals(920, split.height)
        assertEquals(170, split.density)
        assertEquals(0, (split.resolution.width - split.width) % 4)
        assertEquals(0, (split.resolution.height - split.height) % 4)
        assertTrue(split.width * 160 / split.density >= 800)
        assertTrue(split.height * 160 / split.density >= 432)

        // Tesla fullscreen: 1500x950 CSS @ 1.22 DPR = 1830x1159 physical px -> stays full 1080p height.
        val full = AapVideoConfig.fit(1080, 60, 1500, 950, capWidth = 1830, capHeight = 1159)
        assertEquals(AapVideoConfig.fit(1080, 60, 1500, 950), full)

        // Tiny window must never drop 1080p below 720p short-edge.
        val tiny = AapVideoConfig.fit(1080, 60, 500, 400, capWidth = 500, capHeight = 400)
        assertEquals(AapResolution.P1080, tiny.resolution)
        assertTrue("height ${tiny.height} >= 720", tiny.height >= 720)
        assertEquals(0, (tiny.resolution.width - tiny.width) % 4)
        assertEquals(0, (tiny.resolution.height - tiny.height) % 4)
    }
}
