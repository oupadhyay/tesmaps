package com.tesmaps.app

/** Whether Android gets hints about the work of the video threads. See [VideoBoost]. */
enum class PerformanceHint(val id: String) {
    OFF("off"),
    ON("on"),

    /** Prefers the small cores. Needs Android 15. */
    EFFICIENT("efficient");

    companion object {
        fun fromId(id: String?): PerformanceHint? = entries.firstOrNull { it.id == id }
    }
}

/** Behaviour that only a phone in a car can prove, so it can change there without a new build. */
data class Tuning(
    /** Android Auto makes new frames only as fast as the car's connection takes them. */
    val flowControl: Boolean = true,
    /** Follow [HeatRule]. Off: only log it. */
    val heatCap: Boolean = false,
    /**
     * Acknowledge Android Auto's data at once, see [QuickAck]. It costs 10 to 45 us per frame on the emulator and
     * takes away a wait of up to 45 ms for frames above 16 KB.
     */
    val quickAck: Boolean = true,
    val performanceHint: PerformanceHint = PerformanceHint.ON,
    /** For measurements: a fixed limit. 0 for none. */
    val fpsLimit: Int = 0,
) {
    fun maxFps(heatRuleFps: Int): Int = when {
        fpsLimit > 0 -> fpsLimit
        heatCap -> heatRuleFps
        else -> HeatRule.FULL
    }

    override fun toString() =
        "flow=${onOff(flowControl)} cap=${onOff(heatCap)} hint=${performanceHint.id} fps=$fpsLimit quickack=${onOff(quickAck)}"

    /** Changes what is given and valid, and keeps the rest. */
    fun with(flow: String?, cap: String?, hint: String?, fps: Int?, quickack: String? = null): Tuning = copy(
        flowControl = switch(flow) ?: flowControl,
        heatCap = switch(cap) ?: heatCap,
        quickAck = switch(quickack) ?: quickAck,
        performanceHint = PerformanceHint.fromId(hint) ?: performanceHint,
        fpsLimit = fps?.takeIf { it == 0 || it in 5..60 } ?: fpsLimit,
    )

    private companion object {
        fun onOff(on: Boolean) = if (on) "on" else "off"
        fun switch(text: String?): Boolean? = when (text) {
            "on" -> true
            "off" -> false
            else -> null
        }
    }
}
