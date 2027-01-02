package com.tesmaps.app

import android.content.SharedPreferences
import com.tesmaps.net.WebTransportBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TuningTest {
    private fun settings(vararg pairs: Pair<String, String>): (String) -> String? = mapOf(*pairs)::get

    @Test
    fun defaultTuningEnablesNineProvenFlagsAndAllOffMatches041Parity() {
        val default = Tuning()
        assertEquals(16, Flag.entries.size)
        assertEquals(
            setOf(
                Flag.QUICK_ACK,
                Flag.BBR,
                Flag.NATIVE_FIT,
                Flag.HEAT_CAP,
                Flag.TOUCH,
                Flag.DATAGRAM_TOUCH,
                Flag.PACER,
                Flag.BURST_DRAIN,
                Flag.OUTAGE,
            ),
            default.flags,
        )
        assertTrue(default.heatCap)
        assertEquals(PerformanceHint.OFF, default.performanceHint)
        assertEquals(0, default.fpsLimit)
        assertEquals(listOf("touch", "datagram_touch", "pacer", "burst_drain", "outage"), default.pageFlags)

        assertEquals(
            WebTransportBridge.NetworkOptions(
                congestionMode = WebTransportBridge.CongestionMode.BBR,
                longQueue = false,
                datagramTouch = true,
            ),
            default.toNetworkOptions(),
        )

        val defaultAap = default.toAapOptions()
        assertFalse(defaultAap.flowControl)
        assertEquals(8, defaultAap.videoWindow)
        assertFalse(defaultAap.preferAes128)
        assertNull(defaultAap.readHook)

        assertEquals(
            "flow=off quickack=on aap_window=off aes128=off bbr=on net=off queue=off native_fit=on cap=on " +
                "thermal_gov=off touch=on datagram_touch=on pacer=on burst_drain=on outage=on heartbeat=off " +
                "hint=off fps=0",
            default.toString(),
        )

        // ALL_OFF preserves exact 0.4.1 behavioral parity.
        val allOff = Tuning.ALL_OFF
        assertTrue(allOff.flags.isEmpty())
        assertFalse(allOff.heatCap)
        assertEquals(emptyList<String>(), allOff.pageFlags)
        assertEquals(
            WebTransportBridge.NetworkOptions(
                congestionMode = WebTransportBridge.CongestionMode.CUBIC,
                longQueue = false,
                datagramTouch = false,
            ),
            allOff.toNetworkOptions(),
        )
        assertEquals(
            "flow=off quickack=off aap_window=off aes128=off bbr=off net=off queue=off native_fit=off cap=off " +
                "thermal_gov=off touch=off datagram_touch=off pacer=off burst_drain=off outage=off heartbeat=off " +
                "hint=off fps=0",
            allOff.toString(),
        )
    }

    @Test
    fun bbrAndNetworkAreMutuallyExclusiveInBothDirections() {
        val bbr = Tuning.ALL_OFF.with(Flag.BBR, true)
        assertTrue(Flag.BBR in bbr)
        assertFalse(Flag.NETWORK in bbr)
        assertEquals(WebTransportBridge.CongestionMode.BBR, bbr.toNetworkOptions().congestionMode)

        // Enabling NETWORK disables BBR.
        val net = bbr.with(Flag.NETWORK, true)
        assertTrue(Flag.NETWORK in net)
        assertFalse(Flag.BBR in net)
        assertEquals(WebTransportBridge.CongestionMode.HOTSPOT, net.toNetworkOptions().congestionMode)

        // Enabling BBR disables NETWORK.
        val backToBbr = net.with(Flag.BBR, true)
        assertTrue(Flag.BBR in backToBbr)
        assertFalse(Flag.NETWORK in backToBbr)
        assertEquals(WebTransportBridge.CongestionMode.BBR, backToBbr.toNetworkOptions().congestionMode)

        // Disabling active congestion mode returns to CUBIC (0.4.1).
        val cubic = backToBbr.with(Flag.BBR, false)
        assertEquals(WebTransportBridge.CongestionMode.CUBIC, cubic.toNetworkOptions().congestionMode)

        // Broadcast setting overrides preserve mutual exclusion from default (BBR ON) too.
        val fromDefaultToNet = Tuning().with(settings("net" to "on"))
        assertTrue(Flag.NETWORK in fromDefaultToNet)
        assertFalse(Flag.BBR in fromDefaultToNet)
        val viaSettings = bbr.with(settings("net" to "on"))
        assertEquals(setOf(Flag.NETWORK), viaSettings.flags)
        val viaSettingsBack = viaSettings.with(settings("bbr" to "on"))
        assertEquals(setOf(Flag.BBR), viaSettingsBack.flags)
    }

    @Test
    fun networkAndAapOptionsReflectEnabledFlags() {
        val tuning = Tuning(
            setOf(
                Flag.FLOW,
                Flag.AAP_WINDOW,
                Flag.AES128,
                Flag.BBR,
                Flag.LONG_QUEUE,
                Flag.DATAGRAM_TOUCH,
            ),
        )
        assertEquals(
            WebTransportBridge.NetworkOptions(
                congestionMode = WebTransportBridge.CongestionMode.BBR,
                longQueue = true,
                datagramTouch = true,
            ),
            tuning.toNetworkOptions(),
        )
        val aap = tuning.toAapOptions()
        assertTrue(aap.flowControl)
        assertEquals(16, aap.videoWindow)
        assertTrue(aap.preferAes128)
    }

    @Test
    fun changesOnlyWhatIsGivenAndValid() {
        val tuning = Tuning.ALL_OFF.with(settings("net" to "on", "touch" to "on", "hint" to "efficient"))
        assertEquals(Tuning(setOf(Flag.NETWORK, Flag.TOUCH), performanceHint = PerformanceHint.EFFICIENT), tuning)
        assertEquals(tuning, tuning.with(settings("net" to "maybe", "cap" to "", "hint" to "fast", "fps" to "500", "fps" to "4")))
        assertEquals(tuning.with(Flag.NETWORK, false), tuning.with(settings("net" to "off")))

        // All 4 PerformanceHint IDs parse cleanly.
        for (hint in PerformanceHint.entries) {
            assertEquals(hint, Tuning().with(settings("hint" to hint.id)).performanceHint)
        }
        // Valid fps bounds: 0 and 5..60.
        assertEquals(5, Tuning().with(settings("fps" to "5")).fpsLimit)
        assertEquals(60, Tuning().with(settings("fps" to "60")).fpsLimit)
        assertEquals(0, Tuning(fpsLimit = 30).with(settings("fps" to "0")).fpsLimit)
    }

    @Test
    fun eachFlagCanBeSwitchedByItself() {
        for (flag in Flag.entries) {
            val on = Tuning.ALL_OFF.with(settings(flag.id to "on"))
            assertEquals(setOf(flag), on.flags)
            assertEquals(Tuning.ALL_OFF, on.with(settings(flag.id to "off")))
        }
    }

    @Test
    fun whatIsStoredComesBackTheSame() {
        val tuning = Tuning(
            flags = setOf(Flag.FLOW, Flag.QUICK_ACK, Flag.BBR, Flag.HEAT_CAP, Flag.THERMAL_GOV, Flag.OUTAGE, Flag.PACER),
            performanceHint = PerformanceHint.DECIMATED,
            fpsLimit = 30,
        )
        assertEquals(tuning, Tuning().with(tuning.settings()::get))
    }

    @Test
    fun thePageGetsOnlyItsSixPageFlags() {
        assertEquals(
            listOf("touch", "datagram_touch", "pacer", "burst_drain", "outage", "heartbeat"),
            Tuning(Flag.entries.toSet()).pageFlags,
        )
        assertEquals(
            emptyList<String>(),
            Tuning(
                setOf(
                    Flag.FLOW,
                    Flag.QUICK_ACK,
                    Flag.AAP_WINDOW,
                    Flag.AES128,
                    Flag.BBR,
                    Flag.LONG_QUEUE,
                    Flag.NATIVE_FIT,
                    Flag.HEAT_CAP,
                    Flag.THERMAL_GOV,
                ),
            ).pageFlags,
        )
        assertTrue(Flag.NETWORK in Tuning(setOf(Flag.NETWORK)))
        assertFalse(Flag.FLOW in Tuning(setOf(Flag.NETWORK)))
    }

    @Test
    fun theHeatRuleCountsOnlyIfItIsOnAndAFixedLimitGoesFirst() {
        assertEquals(60, Tuning.ALL_OFF.maxFps(heatRuleFps = 30))
        assertEquals(30, Tuning().maxFps(heatRuleFps = 30))
        assertEquals(20, Tuning(fpsLimit = 20).maxFps(heatRuleFps = 30))
    }

    @Test
    fun onlySessionInitAapFlagsTriggerRestartNotQuickAck() {
        assertEquals(setOf(Flag.NATIVE_FIT), SmokeTestForegroundService.aapSessionInitFlags(Tuning()))
        assertEquals(
            emptySet<Flag>(),
            SmokeTestForegroundService.aapSessionInitFlags(Tuning(setOf(Flag.QUICK_ACK, Flag.BBR, Flag.HEAT_CAP, Flag.THERMAL_GOV, Flag.PACER))),
        )
        assertEquals(
            setOf(Flag.FLOW, Flag.AAP_WINDOW, Flag.AES128, Flag.NATIVE_FIT),
            SmokeTestForegroundService.aapSessionInitFlags(
                Tuning(setOf(Flag.FLOW, Flag.QUICK_ACK, Flag.AAP_WINDOW, Flag.AES128, Flag.NATIVE_FIT, Flag.TOUCH)),
            ),
        )
    }

    @Test
    fun androidAutoIsTriedAgainSoonAndThenLessOften() {
        assertEquals(listOf(1_000L, 1_000L, 2_000L, 5_000L, 5_000L), (0..4).map(AndroidAutoSource::retryDelayMs))
    }

    @Test
    fun pairingStorePersistsOnlyNonDefaultTuningOverridesAndRoundTripsCleanly() {
        val backing = LinkedHashMap<String, Any?>()
        val store = PairingStore(InMemorySharedPreferences(backing))

        // Empty store yields default Tuning() (the 6 proven flags ON).
        assertEquals(Tuning(), store.getTuning())

        // Storing a customized Tuning persists only entries that differ from default (including turning defaults OFF).
        val custom = Tuning(
            flags = setOf(
                Flag.FLOW,
                Flag.QUICK_ACK,
                Flag.BBR,
                Flag.HEAT_CAP,
                Flag.THERMAL_GOV,
                Flag.DATAGRAM_TOUCH,
                Flag.HEARTBEAT,
            ),
            performanceHint = PerformanceHint.EFFICIENT,
            fpsLimit = 30,
        )
        store.setTuning(custom)
        assertEquals(custom, store.getTuning())
        assertEquals(
            setOf(
                "tuning_flow",
                "tuning_native_fit",
                "tuning_thermal_gov",
                "tuning_touch",
                "tuning_pacer",
                "tuning_burst_drain",
                "tuning_outage",
                "tuning_heartbeat",
                "tuning_hint",
                "tuning_fps",
            ),
            backing.keys,
        )
        assertEquals("off", backing["tuning_native_fit"])
        assertEquals("off", backing["tuning_outage"])
        assertEquals("off", backing["tuning_touch"])
        assertEquals("off", backing["tuning_pacer"])
        assertEquals("off", backing["tuning_burst_drain"])
        assertEquals("on", backing["tuning_flow"])

        // Turning everything back to default removes persisted tuning keys.
        store.setTuning(Tuning())
        assertEquals(Tuning(), store.getTuning())
        assertTrue(backing.isEmpty())

        // Even if prefs somehow contained both bbr=on and net=on, mutual exclusion holds on load.
        backing["tuning_bbr"] = "on"
        backing["tuning_net"] = "on"
        val loaded = store.getTuning()
        assertFalse(Flag.BBR in loaded && Flag.NETWORK in loaded)
        assertTrue(Flag.NETWORK in loaded)
    }

    private class InMemorySharedPreferences(private val map: MutableMap<String, Any?>) : SharedPreferences {
        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = key in map
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
                if (key == null) return@apply
                if (value == null) removals.add(key) else pending[key] = value
            }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = this
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) { removals.add(key); pending.remove(key) } }
            override fun clear() = apply { clearAll = true; pending.clear(); removals.clear() }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                for (k in removals) map.remove(k)
                map.putAll(pending)
            }
        }
    }
}
