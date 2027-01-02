package com.tesmaps.app

import com.tesmaps.aap.AapSession
import com.tesmaps.aap.AapSessionOptions
import com.tesmaps.net.WebTransportBridge
import java.net.Socket

/**
 * Controls Android PerformanceHintManager (ADPF) behavior for video pipeline threads.
 * See [VideoBoost]. Defaults to [OFF] so zero Binder IPCs are emitted unless explicitly enabled.
 */
enum class PerformanceHint(val id: String) {
    OFF("off"),
    /** Legacy 0.4.1 cadence: 60 Hz reports while thermal status < MODERATE. */
    ON("on"),
    /** Decimated 20-frame (~3 Hz) heartbeat + spike/shift reports + THERMAL_STATUS_LIGHT cutoff. */
    DECIMATED("decimated"),
    /** Android 15+ setPreferPowerEfficiency(true) + decimated heartbeat + THERMAL_STATUS_LIGHT cutoff. */
    EFFICIENT("efficient");

    companion object {
        fun fromId(id: String?): PerformanceHint? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Independent behavioral/algorithmic feature flags since 0.4.1.
 *
 * The 6 flags proven on live Pixel 9 Pro XL hotspot testing ([Tuning.DEFAULT_FLAGS]) default to ON;
 * opt-in/unproven flags remain OFF by default, and [Tuning.ALL_OFF] reproduces exact 0.4.1 policy.
 * Pure efficiency wins that do not change protocol, timing, or policy semantics (zero-copy buffers,
 * Annex-B scan, pooled WebSocket, fast PrivacyFilter, `/proc/self/smaps_rollup`, cached WebGL2)
 * stay always enabled.
 */
enum class Flag(
    /** Identifier used by [Tuning.with], telemetry logs, `transport.json`, and `PairingStore`. */
    val id: String,
    /** Short human-readable label for the phone's "Try changes" list. */
    val label: String,
    /** True if the car web client reads and applies this flag from `transport.json`. */
    val isForPage: Boolean = false,
) {
    /** Pace Android Auto MEDIA_ACKs using downstream frame delivery confirmations (restarts AA on toggle). */
    FLOW("flow", "Pause Android Auto when the link is slow"),

    /** Set Linux TCP_QUICKACK after every Android Auto socket read (eliminates up to 40 ms delayed-ACK stalls). */
    QUICK_ACK("quickack", "Quick answers to Android Auto"),

    /** Widen AA video window from 8 (0.4.1) to 16 frames for burst absorption (restarts AA on toggle). */
    AAP_WINDOW("aap_window", "Wider Android Auto frame window (16)"),

    /** Reorder AAP TLS cipher suites to prefer hardware AES-128-GCM (restarts AA on toggle). */
    AES128("aes128", "Prefer AES-128-GCM for Android Auto"),

    /** Custom TesmapsBbr QUIC congestion control + UDP socket tuning (mutually exclusive with [NETWORK]). */
    BBR("bbr", "BBR congestion control + UDP tuning"),

    /** Hotspot pause-tolerant QUIC controller + 128 KB in-QUIC video cap + silence probes (mutually exclusive with [BBR]). */
    NETWORK("net", "Hotspot pause-tolerant QUIC + probes"),

    /** Expand WebTransport video queue from 60 frames (1 s) to 180 frames (3 s). */
    LONG_QUEUE("queue", "Longer video queue (3 s)"),

    /** Cap 1080p active picture to the car display's physical pixels (saves GPU/encoder heat in split-screen). */
    NATIVE_FIT("native_fit", "Fit 1080p to car screen pixels"),

    /** Smoothly pace Android Auto to locked 30 fps via VideoAcks before Pixel's 0.89 thermal cliff. */
    HEAT_CAP("cap", "Cap to 30 fps before thermal throttle"),

    /** Automatically step resolution/fps down (`1080p60 -> 720p60 -> 720p30`) on sustained MODERATE heat. */
    THERMAL_GOV("thermal_gov", "Auto step-down resolution when hot"),

    /** Send touch moves on leading edge immediately instead of waiting for requestAnimationFrame. */
    TOUCH("touch", "Send touches at once", isForPage = true),

    /** Send WebTransport TOUCH_ACTION_MOVE via unreliable datagrams (`0x10`) with backpressure drop. */
    DATAGRAM_TOUCH("datagram_touch", "Unreliable UDP datagram touch moves", isForPage = true),

    /** Low-latency FramePacer (2.5s jitter window, 36 ms cap, convex catch-up, 500 ms touch boost). */
    PACER("pacer", "Low-latency pacer + touch boost", isForPage = true),

    /** Drawing-gated decoder burst drain + first-frame priming gate (prevents burst IDR storms). */
    BURST_DRAIN("burst_drain", "Drain burst decode spikes cleanly", isForPage = true),

    /** Keep connection alive through radio outages (20s timeout, phone HTTP probe, fast reconnect). */
    OUTAGE("outage", "Keep connection through outages", isForPage = true),

    /** Send 50 ms tiny WebTransport keep-alive datagrams in alternating minutes to prevent Wi-Fi sleep. */
    HEARTBEAT("heartbeat", "Heartbeat from the car", isForPage = true);

    companion object {
        fun fromId(id: String): Flag? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Runtime-tunable behavioral flags & thermal controls.
 * Defaults to [DEFAULT_FLAGS]; use [ALL_OFF] for exact 0.4.1 behavioral parity.
 */
data class Tuning(
    val flags: Set<Flag> = DEFAULT_FLAGS,
    val performanceHint: PerformanceHint = PerformanceHint.OFF,
    /** Explicit FPS ceiling for A/B measurements (`0` = no limit, `5..60` = cap). */
    val fpsLimit: Int = 0,
) {
    operator fun contains(flag: Flag): Boolean = flag in flags

    /** Follow `HeatRule` 30 fps ACK-pacing cap when approaching the Pixel thermal cliff. */
    val heatCap: Boolean get() = Flag.HEAT_CAP in flags

    /** Enabled page flag IDs sent to the browser via `transport.json`. */
    val pageFlags: List<String>
        get() = Flag.entries.filter { it.isForPage && it in flags }.map { it.id }

    fun with(flag: Flag, on: Boolean): Tuning {
        val next = if (on) {
            when (flag) {
                Flag.BBR -> (flags - Flag.NETWORK) + Flag.BBR
                Flag.NETWORK -> (flags - Flag.BBR) + Flag.NETWORK
                else -> flags + flag
            }
        } else {
            flags - flag
        }
        return copy(flags = next)
    }

    fun maxFps(heatRuleFps: Int): Int = when {
        fpsLimit > 0 -> fpsLimit
        heatCap -> heatRuleFps
        else -> 60
    }

    fun toNetworkOptions(): WebTransportBridge.NetworkOptions = WebTransportBridge.NetworkOptions(
        congestionMode = when {
            Flag.BBR in flags -> WebTransportBridge.CongestionMode.BBR
            Flag.NETWORK in flags -> WebTransportBridge.CongestionMode.HOTSPOT
            else -> WebTransportBridge.CongestionMode.CUBIC
        },
        longQueue = Flag.LONG_QUEUE in flags,
        datagramTouch = Flag.DATAGRAM_TOUCH in flags,
    )

    fun toAapOptions(readHook: ((Socket) -> AapSession.ReadHook)? = null): AapSessionOptions = AapSessionOptions(
        flowControl = Flag.FLOW in flags,
        videoWindow = if (Flag.AAP_WINDOW in flags) 16 else 8,
        preferAes128 = Flag.AES128 in flags,
        readHook = readHook,
    )

    override fun toString(): String =
        (Flag.entries.map { "${it.id}=${onOff(it in flags)}" } +
            "hint=${performanceHint.id}" +
            "fps=$fpsLimit").joinToString(" ")

    /** Applies any valid key/value overrides from [setting] (names match [toString]). */
    fun with(setting: (String) -> String?): Tuning {
        val changed = Flag.entries.fold(this) { tuning, flag ->
            switch(setting(flag.id))?.let { tuning.with(flag, it) } ?: tuning
        }
        return changed.copy(
            performanceHint = PerformanceHint.fromId(setting(HINT)) ?: performanceHint,
            fpsLimit = setting(FPS)?.toIntOrNull()?.takeIf { it == 0 || it in 5..60 } ?: fpsLimit,
        )
    }

    /** Full map of persisted/broadcastable tuning keys and string values. */
    fun settings(): Map<String, String> =
        toString().split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }

    companion object {
        private const val HINT = "hint"
        private const val FPS = "fps"

        /** Behavioral flags enabled by default: 6 Pixel-proven core flags + outage survival + native 1080p fit + 30 fps heat cap. */
        val DEFAULT_FLAGS: Set<Flag> = setOf(
            Flag.QUICK_ACK,
            Flag.BBR,
            Flag.NATIVE_FIT,
            Flag.HEAT_CAP,
            Flag.TOUCH,
            Flag.DATAGRAM_TOUCH,
            Flag.PACER,
            Flag.BURST_DRAIN,
            Flag.OUTAGE,
        )

        /** Exact 0.4.1 behavioral baseline (all behavioral flags and thermal controls off). */
        val ALL_OFF: Tuning = Tuning(flags = emptySet())

        private fun onOff(on: Boolean) = if (on) "on" else "off"
        private fun switch(text: String?): Boolean? = when (text) {
            "on" -> true
            "off" -> false
            else -> null
        }
    }
}
