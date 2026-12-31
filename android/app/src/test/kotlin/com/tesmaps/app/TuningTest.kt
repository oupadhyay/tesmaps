package com.tesmaps.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TuningTest {
    private fun settings(vararg pairs: Pair<String, String>): (String) -> String? = mapOf(*pairs)::get

    @Test
    fun everythingIsOffByDefault() {
        assertEquals(
            "flow=off quickack=off net=off queue=off touch=off outage=off heartbeat=off cap=off hint=off fps=0",
            Tuning().toString(),
        )
    }

    @Test
    fun changesOnlyWhatIsGivenAndValid() {
        val tuning = Tuning().with(settings("net" to "on", "touch" to "on", "hint" to "efficient"))
        assertEquals(Tuning(setOf(Flag.NETWORK, Flag.TOUCH), performanceHint = PerformanceHint.EFFICIENT), tuning)
        assertEquals(tuning, tuning.with(settings("net" to "maybe", "cap" to "", "hint" to "fast", "fps" to "500")))
        assertEquals(tuning.with(Flag.NETWORK, false), tuning.with(settings("net" to "off")))
    }

    @Test
    fun eachFlagCanBeSwitchedByItself() {
        for (flag in Flag.entries) {
            val on = Tuning().with(settings(flag.id to "on"))
            assertEquals(setOf(flag), on.flags)
            assertEquals(Tuning(), on.with(settings(flag.id to "off")))
        }
    }

    @Test
    fun whatIsStoredComesBackTheSame() {
        val tuning = Tuning(setOf(Flag.FLOW, Flag.OUTAGE), heatCap = true, performanceHint = PerformanceHint.ON, fpsLimit = 30)
        assertEquals(tuning, Tuning().with(tuning.settings()::get))
    }

    @Test
    fun thePageGetsOnlyItsOwnFlags() {
        assertEquals(listOf("touch", "outage", "heartbeat"), Tuning(Flag.entries.toSet()).pageFlags)
        assertEquals(emptyList<String>(), Tuning(setOf(Flag.NETWORK)).pageFlags)
        assertTrue(Flag.NETWORK in Tuning(setOf(Flag.NETWORK)))
        assertFalse(Flag.FLOW in Tuning(setOf(Flag.NETWORK)))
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
