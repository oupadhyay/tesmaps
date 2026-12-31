package com.tesmaps.app

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VideoBoostTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun picksOnlyTheThreadsThatCarryVideo() {
        val names = mapOf(11 to "tesmaps-aap", 12 to "tesmaps-aap-mic", 13 to "tesmaps-wt", 14 to "tesmaps-wt", 15 to "main", 16 to "tesmaps-ws-writ")
        for ((id, name) in names) folder.newFolder(id.toString()).resolve("comm").writeText("$name\n")
        assertArrayEquals(intArrayOf(11, 13, 14, 16), VideoBoost.videoThreads(folder.root).sortedArray())
    }

    @Test
    fun thermalCutoffStopsBoostingAtLightHeat() {
        assertTrue(VideoBoost.isAllowed(0)) // THERMAL_STATUS_NONE
        assertFalse(VideoBoost.isAllowed(1)) // THERMAL_STATUS_LIGHT
        assertFalse(VideoBoost.isAllowed(2)) // THERMAL_STATUS_MODERATE
        assertFalse(VideoBoost.isAllowed(3)) // THERMAL_STATUS_SEVERE
        assertFalse(VideoBoost.isAllowed(4)) // THERMAL_STATUS_CRITICAL
        assertEquals(6_000_000L, VideoBoostPolicy.TARGET_NS)
    }

    @Test
    fun policyDecimatesSteadyBinderIpcsByAtLeast15x() {
        val policy = VideoBoostPolicy()
        var reported = 0
        // Simulate 1 minute of 60 fps steady video (3600 frames) with realistic sub-ms jitter (0.8 ms..1.1 ms).
        for (frame in 0 until 3600) {
            val workNs = 800_000L + (frame % 4) * 100_000L
            if (policy.shouldReport(workNs)) reported++
        }
        // Baseline reported 3600/min. With HEARTBEAT_FRAMES=20, expect ~181/min (>=19.8x reduction).
        assertTrue("Expected <= 240 IPCs/min (>=15x reduction), got $reported", reported <= 240)
        assertTrue("Expected heartbeat reports >= 150/min, got $reported", reported >= 150)
    }

    @Test
    fun policyReportsImmediatelyOnWarningSpikeOrSignificantShiftAndIgnoresInvalidWork() {
        val policy = VideoBoostPolicy()
        // Out-of-range durations must be ignored.
        assertFalse(policy.shouldReport(0L))
        assertFalse(policy.shouldReport(-500L))
        assertFalse(policy.shouldReport(VideoBoostPolicy.MAX_WORK_NS + 1L))

        // First valid frame reports immediately to seed PowerHAL.
        assertTrue(policy.shouldReport(1_000_000L))
        // Small steady work within +/-0.5 ms is suppressed.
        assertFalse(policy.shouldReport(1_200_000L))
        assertFalse(policy.shouldReport(800_000L))
        // A >4 ms warning spike reports immediately.
        assertTrue(policy.shouldReport(4_500_000L))
        // Dropping back to 1.0 ms is both >=25% and >=0.5 ms shift -> reports immediately.
        assertTrue(policy.shouldReport(1_000_000L))
        // Next frame at 1.1 ms is suppressed.
        assertFalse(policy.shouldReport(1_100_000L))
        // Reset allows the very next valid sample to report immediately again.
        policy.reset()
        assertTrue(policy.shouldReport(1_100_000L))
    }

    @Test
    fun allFourPerformanceHintModesEnforceExactThermalCadenceAndTargetSemantics() {
        // 1. OFF: never allowed, never reports, zero target.
        for (thermal in 0..4) {
            assertFalse(VideoBoost.isAllowed(PerformanceHint.OFF, thermal))
            assertEquals(PerformanceHint.OFF, VideoBoostPolicy.effectiveMode(PerformanceHint.OFF, thermal))
        }
        assertEquals(0L, VideoBoostPolicy.targetNs(PerformanceHint.OFF))
        assertFalse(VideoBoostPolicy.preferPowerEfficiency(PerformanceHint.OFF))
        assertFalse(VideoBoostPolicy().shouldReport(1_000_000L, PerformanceHint.OFF))

        // 2. ON (legacy 0.4.1): allowed for NONE(0) and LIGHT(1), stops at MODERATE(2)+, 3 ms target, reports every frame.
        assertTrue(VideoBoost.isAllowed(PerformanceHint.ON, 0))
        assertTrue(VideoBoost.isAllowed(PerformanceHint.ON, 1))
        assertFalse(VideoBoost.isAllowed(PerformanceHint.ON, 2))
        assertFalse(VideoBoost.isAllowed(PerformanceHint.ON, 3))
        assertEquals(PerformanceHint.ON, VideoBoostPolicy.effectiveMode(PerformanceHint.ON, 1))
        assertEquals(PerformanceHint.OFF, VideoBoostPolicy.effectiveMode(PerformanceHint.ON, 2))
        assertEquals(3_000_000L, VideoBoostPolicy.targetNs(PerformanceHint.ON))
        assertFalse(VideoBoostPolicy.preferPowerEfficiency(PerformanceHint.ON))
        val onPolicy = VideoBoostPolicy()
        var onReports = 0
        repeat(120) { if (onPolicy.shouldReport(1_000_000L, PerformanceHint.ON)) onReports++ }
        assertEquals(120, onReports)
        assertFalse(onPolicy.shouldReport(0L, PerformanceHint.ON))
        assertFalse(onPolicy.shouldReport(VideoBoostPolicy.MAX_WORK_NS + 1L, PerformanceHint.ON))

        // 3. DECIMATED: allowed only at NONE(0), stops at LIGHT(1)+, 6 ms target, no power-efficiency flag.
        assertTrue(VideoBoost.isAllowed(PerformanceHint.DECIMATED, 0))
        assertFalse(VideoBoost.isAllowed(PerformanceHint.DECIMATED, 1))
        assertEquals(6_000_000L, VideoBoostPolicy.targetNs(PerformanceHint.DECIMATED))
        assertFalse(VideoBoostPolicy.preferPowerEfficiency(PerformanceHint.DECIMATED))

        // 4. EFFICIENT: Android 15+ power-efficiency flag + decimated cadence + LIGHT(1) cutoff + 6 ms target.
        assertTrue(VideoBoost.isAllowed(PerformanceHint.EFFICIENT, 0))
        assertFalse(VideoBoost.isAllowed(PerformanceHint.EFFICIENT, 1))
        assertEquals(PerformanceHint.EFFICIENT, VideoBoostPolicy.effectiveMode(PerformanceHint.EFFICIENT, 0))
        assertEquals(PerformanceHint.OFF, VideoBoostPolicy.effectiveMode(PerformanceHint.EFFICIENT, 1))
        assertEquals(6_000_000L, VideoBoostPolicy.targetNs(PerformanceHint.EFFICIENT))
        assertTrue(VideoBoostPolicy.preferPowerEfficiency(PerformanceHint.EFFICIENT))
        val efficientPolicy = VideoBoostPolicy()
        var efficientReports = 0
        repeat(3600) { frame ->
            if (efficientPolicy.shouldReport(900_000L + (frame % 3) * 100_000L, PerformanceHint.EFFICIENT)) {
                efficientReports++
            }
        }
        assertTrue("Expected <= 240 IPCs/min in EFFICIENT mode, got $efficientReports", efficientReports <= 240)
        assertTrue("Expected >= 150 IPCs/min in EFFICIENT mode, got $efficientReports", efficientReports >= 150)
    }
}
