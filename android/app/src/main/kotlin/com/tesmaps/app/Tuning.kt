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

/**
 * A change since 0.4.1 that can be turned on and off by itself, to find out on the same drive whether it helps. All off
 * is the behaviour of 0.4.1. Changes that only save work, such as fewer copies, have no flag.
 */
enum class Flag(
    /** For [Tuning.with], the log and the car page. Also the name of the stored setting. */
    val id: String,
    /** In the settings. */
    val label: String,
    /** The car page does it, and learns of it when it connects. */
    val isForPage: Boolean = false,
) {
    /**
     * Android Auto makes new frames only as fast as the car's connection takes them. Turning it on or off restarts
     * Android Auto's picture.
     */
    FLOW("flow", "Pause Android Auto when the link is slow"),

    /**
     * Acknowledge Android Auto's data at once, see [QuickAck]. It costs 10 to 45 us per frame on the emulator and
     * takes away a wait of up to 45 ms for frames above 16 KB. Counts at once.
     */
    QUICK_ACK("quickack", "Quick answers to Android Auto"),

    /** The rules of `link.rs` instead of QUIC's usual ones. Counts from the car's next connection on. */
    NETWORK("net", "New network code"),

    /** Room for 3 s of video instead of 1 s. Counts from the car's next connection on. */
    LONG_QUEUE("queue", "Longer video queue"),

    /** Send a finger movement when it happens instead of at the next screen refresh. */
    TOUCH("touch", "Send touches at once", isForPage = true),

    /** Keep the connection when the link is gone, and look for it more often. */
    OUTAGE("outage", "Keep the connection through outages", isForPage = true),

    /** A tiny packet from the car every 50 ms, in every other minute. */
    HEARTBEAT("heartbeat", "Heartbeat from the car", isForPage = true);

    companion object {
        fun fromId(id: String): Flag? = entries.firstOrNull { it.id == id }
    }
}

/** Behaviour that only a phone in a car can prove, so it can change there without a new build. */
data class Tuning(
    val flags: Set<Flag> = emptySet(),
    /** Follow [HeatRule]. Off: only log it. */
    val heatCap: Boolean = false,
    val performanceHint: PerformanceHint = PerformanceHint.OFF,
    /** For measurements: a fixed limit. 0 for none. */
    val fpsLimit: Int = 0,
) {
    operator fun contains(flag: Flag): Boolean = flag in flags

    /** Sent to the car page before each connection. */
    val pageFlags: List<String> get() = Flag.entries.filter { it.isForPage && it in flags }.map { it.id }

    fun with(flag: Flag, on: Boolean): Tuning = copy(flags = if (on) flags + flag else flags - flag)

    fun maxFps(heatRuleFps: Int): Int = when {
        fpsLimit > 0 -> fpsLimit
        heatCap -> heatRuleFps
        else -> HeatRule.FULL
    }

    override fun toString() =
        (Flag.entries.map { "${it.id}=${onOff(it in flags)}" } + "cap=${onOff(heatCap)}" + "hint=${performanceHint.id}" + "fps=$fpsLimit")
            .joinToString(" ")

    /** Changes what [setting] has and is valid, and keeps the rest. Its names are those of [toString]. */
    fun with(setting: (String) -> String?): Tuning {
        val changed = Flag.entries.fold(this) { tuning, flag -> switch(setting(flag.id))?.let { tuning.with(flag, it) } ?: tuning }
        return changed.copy(
            heatCap = switch(setting(CAP)) ?: heatCap,
            performanceHint = PerformanceHint.fromId(setting(HINT)) ?: performanceHint,
            fpsLimit = setting(FPS)?.toIntOrNull()?.takeIf { it == 0 || it in 5..60 } ?: fpsLimit,
        )
    }

    /** Everything that [with] understands. */
    fun settings(): Map<String, String> = toString().split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }

    companion object {
        private const val CAP = "cap"
        private const val HINT = "hint"
        private const val FPS = "fps"

        private fun onOff(on: Boolean) = if (on) "on" else "off"
        private fun switch(text: String?): Boolean? = when (text) {
            "on" -> true
            "off" -> false
            else -> null
        }
    }
}
