package com.tesmaps.app

import com.tesmaps.aap.AapMicrophone
import com.tesmaps.aap.AapVideoConfig
import com.tesmaps.net.WireFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ThermalGovernorTest {

    @Test
    fun videoPreset720p30AndBackwardsCompatibleLookup() {
        assertEquals(3, VideoPreset.entries.size)
        assertEquals(VideoPreset.P720_30, VideoPreset.fromId("720p30"))
        assertEquals(1280, VideoPreset.P720_30.width)
        assertEquals(720, VideoPreset.P720_30.height)
        assertEquals(30, VideoPreset.P720_30.fps)
        assertEquals(2_500_000, VideoPreset.P720_30.bitrateBps)

        // Backwards-compatible 2-arg dimension lookup keeps 720p -> 720p60 when fps is omitted.
        assertEquals(VideoPreset.P720_60, VideoPreset.fromDimensions(1280, 720))
        assertEquals(VideoPreset.P720_60, VideoPreset.fromDimensions(1280, 720, 60))
        assertEquals(VideoPreset.P720_30, VideoPreset.fromDimensions(1280, 720, 30))
        assertEquals(VideoPreset.P1080_60, VideoPreset.fromDimensions(1920, 1080, 60))

        // Pixel rate ratio: 1080p60 -> 720p30 is 4.5x reduction, 720p60 -> 720p30 is 2.0x reduction.
        assertEquals(4.5, VideoPreset.P1080_60.pixelRatePerSec.toDouble() / VideoPreset.P720_30.pixelRatePerSec, 0.001)
        assertEquals(2.0, VideoPreset.P720_60.pixelRatePerSec.toDouble() / VideoPreset.P720_30.pixelRatePerSec, 0.001)
    }

    @Test
    fun stepsDownOnSustainedModerateHeatAndRespectsCooldownWithoutFlapping() {
        var nowMs = 0L
        val gov = ThermalGovernor(initialPreset = VideoPreset.P1080_60, clockMs = { nowMs })

        // Brief spike to MODERATE (2) for 40s then back to LIGHT (1) must NOT step down.
        assertNull(gov.evaluate(2))
        nowMs += 40_000L
        assertNull(gov.evaluate(2))
        nowMs += 1_000L
        assertNull(gov.evaluate(1)) // Resets hot timer.

        // Sustained MODERATE (2) for 44s still waits, then at 45s steps 1080p60 -> 720p60.
        nowMs += 5_000L
        assertNull(gov.evaluate(2))
        nowMs += 44_000L
        assertNull(gov.evaluate(2))
        nowMs += 1_000L
        val first = gov.evaluate(2)
        assertNotNull(first)
        assertEquals(ThermalGovernor.ActionKind.STEP_DOWN, first!!.kind)
        assertEquals(VideoPreset.P1080_60, first.from)
        assertEquals(VideoPreset.P720_60, first.to)
        assertEquals(VideoPreset.P720_60, gov.currentPreset)
        assertTrue(gov.isSteppedDown)

        // Immediately still hot at SEVERE (3): must honor 120s cooldown before dropping to 720p30.
        nowMs += 60_000L
        assertNull(gov.evaluate(3))
        nowMs += 59_000L
        assertNull(gov.evaluate(3))
        nowMs += 1_000L // 120s elapsed since first step-down
        val second = gov.evaluate(3)
        assertNotNull(second)
        assertEquals(ThermalGovernor.ActionKind.STEP_DOWN, second!!.kind)
        assertEquals(VideoPreset.P720_60, second.from)
        assertEquals(VideoPreset.P720_30, second.to)
        assertEquals(VideoPreset.P720_30, gov.currentPreset)

        // Already at coolest preset: no further step-down.
        nowMs += 300_000L
        assertNull(gov.evaluate(3))
    }

    @Test
    fun stepsBackUpSmoothlyOnlyAfterSustainedCoolAndRespectsUserPinnedPreset() {
        var nowMs = 10_000L
        val gov = ThermalGovernor(initialPreset = VideoPreset.P1080_60, clockMs = { nowMs })

        // Step down twice to 720p30.
        assertNull(gov.evaluate(2))
        nowMs += 45_000L
        assertEquals(VideoPreset.P720_60, gov.evaluate(2)!!.to)
        nowMs += 120_000L
        assertEquals(VideoPreset.P720_30, gov.evaluate(2)!!.to)

        // Thermal drops to LIGHT (1): NOT cool enough to step up.
        nowMs += 200_000L
        assertNull(gov.evaluate(1))

        // Thermal drops to NONE (0), interrupted at 170s by brief LIGHT (1): resets cool timer.
        assertNull(gov.evaluate(0))
        nowMs += 170_000L
        assertNull(gov.evaluate(0))
        nowMs += 5_000L
        assertNull(gov.evaluate(1))

        // Continuous NONE (0) for 180s -> steps up ONE rung: 720p30 -> 720p60.
        nowMs += 5_000L
        assertNull(gov.evaluate(0))
        nowMs += 179_000L
        assertNull(gov.evaluate(0))
        nowMs += 1_000L
        val up1 = gov.evaluate(0)
        assertNotNull(up1)
        assertEquals(ThermalGovernor.ActionKind.STEP_UP, up1!!.kind)
        assertEquals(VideoPreset.P720_30, up1.from)
        assertEquals(VideoPreset.P720_60, up1.to)

        // If user now explicitly pins 720p60, governor must NEVER step up to 1080p60.
        gov.onUserPresetSelected(VideoPreset.P720_60)
        assertFalse(gov.isSteppedDown)
        nowMs += 600_000L
        assertNull(gov.evaluate(0))
        assertEquals(VideoPreset.P720_60, gov.currentPreset)
    }

    @Test
    fun manualUserOverridePausesAutoStepDownDuringGraceWindow() {
        var nowMs = 0L
        val gov = ThermalGovernor(initialPreset = VideoPreset.P1080_60, clockMs = { nowMs })

        // Auto step-down to 720p60.
        gov.evaluate(2)
        nowMs += 45_000L
        assertEquals(VideoPreset.P720_60, gov.evaluate(2)!!.to)

        // User manually overrides back up to 1080p60.
        gov.onUserPresetSelected(VideoPreset.P1080_60)
        assertEquals(VideoPreset.P1080_60, gov.currentPreset)
        assertFalse(gov.isSteppedDown)

        // Stay hot for 170s: still within 180s manual override grace -> must NOT fight the user.
        gov.evaluate(2)
        nowMs += 170_000L
        assertNull(gov.evaluate(2))

        // After 180s grace expires and heat is still sustained -> protects hardware again.
        nowMs += 10_000L
        val decision = gov.evaluate(2)
        assertNotNull(decision)
        assertEquals(VideoPreset.P720_60, decision!!.to)
    }

    @Test
    fun reconnectAndResizeWhileSteppedDownKeepThrottledPresetAndAllowCoolStepUp() {
        var nowMs = 0L
        val gov = ThermalGovernor(initialPreset = VideoPreset.P1080_60, clockMs = { nowMs })

        // Heat up -> step down 1080p60 -> 720p60 -> 720p30.
        gov.evaluate(2)
        nowMs += 45_000L
        assertEquals(VideoPreset.P720_60, gov.evaluate(2)!!.to)
        nowMs += 120_000L
        assertEquals(VideoPreset.P720_30, gov.evaluate(3)!!.to)
        assertEquals(VideoPreset.P1080_60, gov.targetPreset)
        assertTrue(gov.isSteppedDown)

        // Browser reconnects or resizes sending its saved 1080p60 preference while phone is still at thermal 3:
        // must NOT bump the hot phone back up to 1080p60 and must NOT clobber targetPreset or set lockout.
        assertEquals(VideoPreset.P720_30, gov.onClientConfig(VideoPreset.P1080_60))
        assertEquals(VideoPreset.P720_30, gov.currentPreset)
        assertEquals(VideoPreset.P1080_60, gov.targetPreset)
        assertTrue(gov.isSteppedDown)

        // Another resize event still stays at 720p30.
        nowMs += 10_000L
        assertEquals(VideoPreset.P720_30, gov.onClientConfig(VideoPreset.P1080_60))

        // Phone cools to NONE (0) for 180s -> smoothly steps back up 720p30 -> 720p60 -> 1080p60.
        assertNull(gov.evaluate(0))
        nowMs += 180_000L
        val up1 = gov.evaluate(0)
        assertNotNull(up1)
        assertEquals(ThermalGovernor.ActionKind.STEP_UP, up1!!.kind)
        assertEquals(VideoPreset.P720_60, up1.to)

        // Another reconnect while still stepped down at 720p60 keeps 720p60 and preserves cool step-up to 1080p60.
        assertEquals(VideoPreset.P720_60, gov.onClientConfig(VideoPreset.P1080_60))
        nowMs += 180_000L
        val up2 = gov.evaluate(0)
        assertNotNull(up2)
        assertEquals(ThermalGovernor.ActionKind.STEP_UP, up2!!.kind)
        assertEquals(VideoPreset.P1080_60, up2.to)
        assertFalse(gov.isSteppedDown)
    }

    @Test
    fun clientConfigNeverLocksOutThermalProtectionAndHonorsOlderPageCeiling() {
        var nowMs = 0L
        val gov = ThermalGovernor(initialPreset = VideoPreset.P1080_60, clockMs = { nowMs })

        // Initial browser connect reporting 720p60 must not trigger the 180s manual override grace.
        assertEquals(VideoPreset.P720_60, gov.onClientConfig(VideoPreset.P720_60))
        assertEquals(VideoPreset.P720_60, gov.targetPreset)
        gov.evaluate(2)
        nowMs += 45_000L
        assertEquals(VideoPreset.P720_30, gov.evaluate(2)!!.to)

        // An older 0.4.1 page reconnecting with 720p60 while stepped down at 720p30 must stay at 720p30
        // and cap future cool step-up at 720p60.
        assertEquals(VideoPreset.P720_30, gov.onClientConfig(VideoPreset.P720_60))
        assertEquals(VideoPreset.P720_60, gov.targetPreset)
        gov.evaluate(0)
        nowMs += 180_000L
        assertEquals(VideoPreset.P720_60, gov.evaluate(0)!!.to)
        nowMs += 300_000L
        assertNull(gov.evaluate(0))
    }

    @Test
    fun dec29DriveTrajectoryAchievesMassiveIpcAndPixelRateReductions() {
        // Real Dec 29 120-minute thermal trajectory matching ThermalPerfBenchmark.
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

        var nowMs = 0L
        val gov = ThermalGovernor(initialPreset = VideoPreset.P1080_60, clockMs = { nowMs })
        val boostPolicy = VideoBoostPolicy()

        var transitions = 0
        var mpixSecSum = 0.0
        var ipcCount = 0L
        // Step at 5-second ticks across 120 minutes (1440 ticks).
        for (tick in 0 until 120 * 12) {
            val minute = tick / 12
            val th = thermalAt(minute)
            if (gov.evaluate(th) != null) transitions++
            val preset = gov.currentPreset
            mpixSecSum += preset.pixelRatePerSec / 1_000_000.0
            if (VideoBoost.isAllowed(th)) {
                repeat(preset.fps * 5) {
                    if (boostPolicy.shouldReport(1_000_000L)) ipcCount++
                }
            } else {
                boostPolicy.reset()
            }
            nowMs += 5_000L
        }

        val avgMpixPerSec = mpixSecSum / (120 * 12)
        val ipcPerMin = ipcCount.toDouble() / 120.0

        // Zero flapping: exactly 2 transitions (1080p60 -> 720p60 -> 720p30).
        assertEquals(2, transitions)
        assertEquals(VideoPreset.P720_30, gov.currentPreset)
        // VideoBoost IPCs/min drops from 600.0/min -> ~6.0/min (~100x reduction!).
        assertTrue("Expected <= 15 IPCs/min, got $ipcPerMin", ipcPerMin <= 15.0)
        // Average pixel rate drops from 66.24 Mpix/s -> ~44.0 Mpix/s (and steady-state warm load drops 2x to 27.65 Mpix/s).
        assertTrue("Expected avg pixel rate < 48.0 Mpix/s, got $avgMpixPerSec", avgMpixPerSec < 48.0)
    }

    @Test
    fun thermalGovernorIsInactiveWhenFlagIsOffFor041Parity() {
        assertFalse(SmokeTestForegroundService.isThermalGovernorActive(Tuning()))
        assertFalse(SmokeTestForegroundService.isThermalGovernorActive(Tuning(setOf(Flag.FLOW, Flag.BBR, Flag.PACER))))
        assertTrue(SmokeTestForegroundService.isThermalGovernorActive(Tuning(setOf(Flag.THERMAL_GOV))))
    }

    @Test
    fun disablingThermalGovWhileSteppedDownRestoresTargetEvenWhenDisconnected() {
        var nowMs = 0L
        val gov = ThermalGovernor(initialPreset = VideoPreset.P1080_60, clockMs = { nowMs })
        gov.evaluate(2)
        nowMs += 45_000L
        assertEquals(VideoPreset.P720_60, gov.evaluate(2)!!.to)
        assertTrue(gov.isSteppedDown)

        // Disabling Flag.THERMAL_GOV while stepped down returns targetPreset (P1080_60) regardless of streamWanted().
        val restored = SmokeTestForegroundService.resolveThermalGovernorToggle(
            governor = gov,
            enabled = false,
            activePreset = VideoPreset.P720_60,
        )
        assertEquals(VideoPreset.P1080_60, restored)
        assertFalse(gov.isSteppedDown)
        assertEquals(VideoPreset.P1080_60, gov.currentPreset)
        assertEquals(VideoPreset.P1080_60, gov.targetPreset)

        // Disabling when already at target returns null.
        assertNull(
            SmokeTestForegroundService.resolveThermalGovernorToggle(
                governor = gov,
                enabled = false,
                activePreset = VideoPreset.P1080_60,
            ),
        )

        // Re-enabling anchors governor timers to activePreset and returns null.
        assertNull(
            SmokeTestForegroundService.resolveThermalGovernorToggle(
                governor = gov,
                enabled = true,
                activePreset = VideoPreset.P720_60,
            ),
        )
        assertEquals(VideoPreset.P720_60, gov.currentPreset)
        assertEquals(VideoPreset.P720_60, gov.targetPreset)
    }

    @Test
    fun androidAutoSourceDeliverVideoBufferFramesInPlaceWithZeroCopy() {
        var deliveredBuf: ByteArray? = null
        var deliveredOffset = -1
        var deliveredLength = -1
        var deliveredKeyframe = false
        var deliveredProducer: VideoProducer? = null

        val source = AndroidAutoSource(
            identityDir = File("/nonexistent"),
            config = AapVideoConfig.fit(720, 30, 1280, 720),
            microphone = object : AapMicrophone {
                override fun start(onPcm: (ByteArray) -> Unit): Boolean = false
                override fun stop(reason: String) = Unit
            },
            onStatus = { _, _ -> },
            onTouchSent = {},
            night = true,
            onEncodedWireFrameSlice = { buf, off, len, kf, producer ->
                deliveredBuf = buf
                deliveredOffset = off
                deliveredLength = len
                deliveredKeyframe = kf
                deliveredProducer = producer
            },
        )

        val payload = byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22, 0x33)
        val headroom = 24 // >= WireFormat.VIDEO_HEADER_SIZE (16)
        val sharedBuffer = ByteArray(headroom + payload.size)
        System.arraycopy(payload, 0, sharedBuffer, headroom, payload.size)
        val producer = VideoProducer {}

        source.deliverVideoBuffer(sharedBuffer, headroom, payload.size, timestampUs = 987_654L, isKeyframe = true, producer = producer)

        // Must pass the EXACT same backing array (zero-copy) at offset = headroom - 16.
        assertSame(sharedBuffer, deliveredBuf)
        assertSame(producer, deliveredProducer)
        assertEquals(headroom - WireFormat.VIDEO_HEADER_SIZE, deliveredOffset)
        assertEquals(WireFormat.VIDEO_HEADER_SIZE + payload.size, deliveredLength)
        assertTrue(deliveredKeyframe)

        val decoded = WireFormat.decodeVideoFrame(sharedBuffer.copyOfRange(deliveredOffset, deliveredOffset + deliveredLength))
        assertEquals(0, decoded.seq)
        assertEquals(987_654L, decoded.timestampUs)
        assertEquals(1280, decoded.width)
        assertEquals(720, decoded.height)
        assertTrue(decoded.isKeyframe)
        assertArrayEquals(payload, decoded.payload)
    }
}
