package com.tesmaps.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebugTuningReceiverTest {
    @Test
    fun appliesStringAndIntExtrasAcrossAllFourteenFlagsAndControls() {
        val strings = mapOf(
            "flow" to "on",
            "quickack" to "on",
            "aap_window" to "on",
            "aes128" to "on",
            "bbr" to "on",
            "queue" to "on",
            "thermal_gov" to "on",
            "touch" to "on",
            "datagram_touch" to "on",
            "pacer" to "on",
            "burst_drain" to "on",
            "outage" to "on",
            "heartbeat" to "on",
            "cap" to "on",
            "hint" to "decimated",
        )
        val ints = mapOf("fps" to 30)
        val updated = DebugTuningReceiver.applyExtras(
            current = Tuning(),
            getString = strings::get,
            getInt = { k, d -> ints[k] ?: d },
        )
        assertEquals(Flag.entries.toSet() - Flag.NETWORK, updated.flags)
        assertTrue(updated.heatCap)
        assertEquals(PerformanceHint.DECIMATED, updated.performanceHint)
        assertEquals(30, updated.fpsLimit)

        // Clearing fps via `--ei fps 0` and switching BBR -> NETWORK via `--es net on`.
        val switched = DebugTuningReceiver.applyExtras(
            current = updated,
            getString = mapOf("net" to "on", "hint" to "on")::get,
            getInt = { k, d -> if (k == "fps") 0 else d },
        )
        assertFalse(Flag.BBR in switched)
        assertTrue(Flag.NETWORK in switched)
        assertEquals(PerformanceHint.ON, switched.performanceHint)
        assertEquals(0, switched.fpsLimit)
    }
}
