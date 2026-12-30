package com.tesmaps.app

import org.junit.Assert.assertEquals
import org.junit.Test

class HeatRuleTest {
    private val rule = HeatRule()
    private var now = 0L

    /** Goes on for [minutes] with a headroom that moves evenly to [to], and returns the minutes with a limit. */
    private fun run(minutes: Double, status: Int, from: Double, to: Double = from): Double {
        val steps = (minutes * 60_000 / HeatRule.INTERVAL_MS).toInt()
        var limited = 0
        for (i in 1..steps) {
            now += HeatRule.INTERVAL_MS
            if (rule.update(now, status, (from + (to - from) * i / steps).toFloat()) == HeatRule.REDUCED) limited++
        }
        return limited * HeatRule.INTERVAL_MS / 60_000.0
    }

    @Test
    fun aSteadyLevel2KeepsAllFrames() {
        // 2026-12-26: 15 minutes at level 2 with 58 fps, and level 3 never came.
        run(30.0, status = 1, from = 0.80)
        assertEquals(0.0, run(15.0, status = 2, from = 0.90, to = 0.93), 0.0)
    }

    @Test
    fun limitsShortlyBeforeLevel3() {
        run(6.0, status = 1, from = 0.75, to = 0.85)
        val limited = run(6.0, status = 2, from = 0.85, to = 1.0)
        assertEquals(3.0, limited, 1.0)
    }

    @Test
    fun aFastRiseAtLevel1IsNotEnough() {
        assertEquals(0.0, run(4.0, status = 1, from = 0.5, to = 0.85), 0.0)
    }

    @Test
    fun letsGoOnlyAfterThreeCoolMinutes() {
        run(2.0, status = 3, from = 1.02)
        run(2.5, status = 2, from = 0.90)
        run(0.5, status = 2, from = 0.95) // Warmer again, so the wait starts over.
        assertEquals(HeatRule.REDUCED, rule.fps)
        run(3.0, status = 2, from = 0.90)
        assertEquals(HeatRule.REDUCED, rule.fps)
        run(0.5, status = 2, from = 0.90)
        assertEquals(HeatRule.FULL, rule.fps)
    }

    @Test
    fun withoutHeadroomItOnlyFollowsLevel3() {
        assertEquals(0.0, run(20.0, status = 2, from = Double.NaN), 0.0)
        assertEquals(1.0, run(1.0, status = 3, from = Double.NaN), 0.0)
        run(20.0, status = 2, from = Double.NaN)
        assertEquals(HeatRule.REDUCED, rule.fps)
        run(4.0, status = 1, from = Double.NaN)
        assertEquals(HeatRule.FULL, rule.fps)
    }
}
