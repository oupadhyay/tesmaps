package com.tesmaps.app

import org.junit.Assert.assertEquals
import org.junit.Test

class TuningTest {
    @Test
    fun changesOnlyWhatIsGivenAndValid() {
        val tuning = Tuning().with(flow = "off", cap = null, hint = "efficient", fps = null)
        assertEquals(Tuning(flowControl = false, performanceHint = PerformanceHint.EFFICIENT), tuning)
        assertEquals(tuning, tuning.with(flow = "maybe", cap = "", hint = "fast", fps = 500))
        assertEquals("flow=off cap=off hint=efficient fps=0 quickack=off", tuning.toString())
    }

    @Test
    fun switchesQuickAcknowledgements() {
        val on = Tuning(quickAck = false).with(flow = null, cap = null, hint = null, fps = null, quickack = "on")
        assertEquals(Tuning(quickAck = true), on)
        assertEquals(on, on.with(flow = null, cap = null, hint = null, fps = null))
        assertEquals(Tuning(quickAck = false), on.with(flow = null, cap = null, hint = null, fps = null, quickack = "off"))
    }

    @Test
    fun theHeatRuleCountsOnlyIfItIsOnAndAFixedLimitGoesFirst() {
        assertEquals(60, Tuning().maxFps(heatRuleFps = 30))
        assertEquals(30, Tuning(heatCap = true).maxFps(heatRuleFps = 30))
        assertEquals(20, Tuning(heatCap = true, fpsLimit = 20).maxFps(heatRuleFps = 30))
    }

    @Test
    fun androidAutoIsTriedAgainSoonAndThenLessOften() {
        assertEquals(listOf(1_000L, 1_000L, 2_000L, 5_000L, 5_000L), (0..4).map(AndroidAutoSource::retryDelayMs))
    }
}
