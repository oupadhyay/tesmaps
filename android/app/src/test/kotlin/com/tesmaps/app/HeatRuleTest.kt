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
    fun coolAndMildDrivesStayAtFull60Fps() {
        assertEquals(0.0, run(15.0, status = 0, from = 0.60, to = 0.78), 0.0)
        assertEquals(0.0, run(15.0, status = 1, from = 0.80, to = 0.84), 0.0)
    }

    @Test
    fun singleWarmBlipDoesNotFalseTrigger() {
        run(5.0, status = 1, from = 0.80)
        now += HeatRule.INTERVAL_MS
        assertEquals(HeatRule.FULL, rule.update(now, 1, 0.86f))
        now += HeatRule.INTERVAL_MS
        assertEquals(HeatRule.FULL, rule.update(now, 1, 0.82f))
    }

    @Test
    fun engagesBeforePixel089CliffWhileStillThermalLight() {
        // Mirrors Trip 3 min 14..19: sustained 0.85..0.87 at status=1 before the 0.89 cliff.
        assertEquals(0.0, run(5.0, status = 1, from = 0.76, to = 0.83), 0.0)
        val limited = run(3.0, status = 1, from = 0.85, to = 0.87)
        assertEquals(HeatRule.REDUCED, rule.fps)
        assertEquals(2.5, limited, 0.5)
    }

    @Test
    fun immediateEngageAt088CliffEdgeOrModerateThermalStatus() {
        now += HeatRule.INTERVAL_MS
        assertEquals(HeatRule.REDUCED, rule.update(now, status = 1, headroom = 0.88f))
    }

    @Test
    fun releasesOnlyAfterTwoCoolMinutesAtOrBelow081() {
        now += HeatRule.INTERVAL_MS
        assertEquals(HeatRule.REDUCED, rule.update(now, status = 2, headroom = 0.92f))
        // 0.83 is still above LET_GO_BELOW (0.81), so it must hold 30 fps without flapping.
        run(4.0, status = 1, from = 0.83)
        assertEquals(HeatRule.REDUCED, rule.fps)
        // Cool to 0.80 for 1.5 min, then bump to 0.83 -> resets cool timer.
        run(1.5, status = 1, from = 0.80)
        run(0.5, status = 1, from = 0.83)
        assertEquals(HeatRule.REDUCED, rule.fps)
        // Full 2 min at 0.80 releases back to 60 fps.
        run(2.0, status = 1, from = 0.80)
        assertEquals(HeatRule.REDUCED, rule.fps)
        run(0.5, status = 1, from = 0.80)
        assertEquals(HeatRule.FULL, rule.fps)
    }

    @Test
    fun withoutHeadroomItFollowsThermalStatusModerate() {
        assertEquals(0.0, run(20.0, status = 1, from = Double.NaN), 0.0)
        assertEquals(1.0, run(1.0, status = 2, from = Double.NaN), 0.0)
        run(2.0, status = 1, from = Double.NaN)
        assertEquals(HeatRule.REDUCED, rule.fps)
        run(0.5, status = 1, from = Double.NaN)
        assertEquals(HeatRule.FULL, rule.fps)
    }
}
