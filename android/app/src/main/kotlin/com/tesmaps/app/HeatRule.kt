package com.tesmaps.app

/**
 * Decides whether pacing Android Auto to 30 frames per second (via `VideoAcks`) keeps full resolution crisp
 * while preventing Pixel thermal throttling.
 *
 * Real Pixel 9 Pro XL car telemetry (1,067 samples across 3 drives) showed Android Auto dropping abruptly from
 * 57–59 fps to 21–27 fps right around `thermalHeadroom = 0.89–0.91` — while `thermalStatus` is still `LIGHT` (1),
 * 4–6 minutes before `MODERATE` (2) fires. Engaging locked 30 fps at `0.85` (sustained 60 s), `0.88` (immediate),
 * `status >= MODERATE`, or a rising trend forecasting `>= 0.89` within 2 min cuts GPU/encoder load in half BEFORE
 * the cliff without restarting Android Auto or dropping resolution.
 *
 * It releases back to 60 fps once cool (`status < MODERATE` and `headroom <= 0.81`) for [COOL_MS].
 * There is no 45 fps step: on a 60 Hz display, 45 fps judders unevenly while 30 fps locks cleanly to 2 ticks/frame.
 *
 * The app only watches this rule and logs it unless [Flag.HEAT_CAP] (`cap=on`) is enabled.
 */
class HeatRule {
    private class Reading(val atMs: Long, val headroom: Float)

    private val readings = ArrayDeque<Reading>()
    private var prevHeadroom: Float = Float.NaN
    private var warmSinceMs: Long? = null
    private var coolSinceMs: Long? = null
    private var lastUpdateMs: Long = Long.MIN_VALUE

    /** What the rule asks for now. */
    @Volatile
    var fps = FULL
        private set

    /** [headroom] is 1.0 at the start of level 3, or NaN if Android does not say. Call about every 30 s. */
    fun update(nowMs: Long, status: Int, headroom: Float): Int {
        // Clear stale sustain timers after a long disconnected gap between trips.
        if (lastUpdateMs != Long.MIN_VALUE && nowMs - lastUpdateMs > STALE_GAP_MS) {
            readings.clear()
            prevHeadroom = Float.NaN
            warmSinceMs = null
            coolSinceMs = null
        }
        lastUpdateMs = nowMs

        val hasHeadroom = !headroom.isNaN()
        // Use the 2-sample minimum for trend forecasting so a single noisy sensor spike never false-triggers.
        val confirmed = if (hasHeadroom && !prevHeadroom.isNaN()) minOf(headroom, prevHeadroom) else Float.NaN
        if (hasHeadroom) prevHeadroom = headroom

        val forecasted = if (hasHeadroom) forecast(nowMs, headroom, confirmed) else Float.NaN
        val sustainedWarm = if (hasHeadroom && headroom >= WARM_HEADROOM) {
            val since = warmSinceMs ?: nowMs
            warmSinceMs = since
            nowMs - since >= WARM_SUSTAIN_MS
        } else {
            warmSinceMs = null
            false
        }

        val near = status >= MODERATE ||
            (hasHeadroom && headroom >= IMMEDIATE_HEADROOM) ||
            sustainedWarm ||
            (status >= LIGHT && !confirmed.isNaN() && confirmed >= FORECAST_FLOOR && forecasted >= CLIFF_HEADROOM)

        if (near) {
            coolSinceMs = null
            fps = REDUCED
        } else if (fps == REDUCED) {
            val cool = status < MODERATE && (!hasHeadroom || headroom <= LET_GO_BELOW)
            val since = coolSinceMs ?: nowMs
            coolSinceMs = if (cool) since else null
            if (cool && nowMs - since >= COOL_MS) {
                coolSinceMs = null
                fps = FULL
            }
        }
        return fps
    }

    /** The headroom [AHEAD_MS] from now if the confirmed trend goes on. NaN without enough readings. */
    private fun forecast(nowMs: Long, headroom: Float, confirmed: Float): Float {
        readings.addLast(Reading(nowMs, headroom))
        while (nowMs - readings.first().atMs > TREND_MS) readings.removeFirst()
        if (confirmed.isNaN()) return Float.NaN
        val first = readings.first()
        val spanMs = nowMs - first.atMs
        if (confirmed >= CLIFF_HEADROOM) return confirmed
        if (spanMs < TREND_MS / 2) return Float.NaN
        return confirmed + (confirmed - first.headroom) * AHEAD_MS / spanMs
    }

    companion object {
        const val FULL = 60
        const val REDUCED = 30
        const val INTERVAL_MS = 30_000L
        private const val LIGHT = 1
        private const val MODERATE = 2
        private const val WARM_HEADROOM = 0.85f
        private const val WARM_SUSTAIN_MS = 60_000L
        private const val IMMEDIATE_HEADROOM = 0.88f
        private const val FORECAST_FLOOR = 0.82f
        private const val CLIFF_HEADROOM = 0.89f
        private const val TREND_MS = 3 * 60_000L
        private const val AHEAD_MS = 2 * 60_000L
        private const val COOL_MS = 2 * 60_000L
        private const val STALE_GAP_MS = 3 * INTERVAL_MS
        /** Hysteresis floor (~1.2 C below WARM_HEADROOM) to prevent 60<->30 flapping. */
        private const val LET_GO_BELOW = 0.81f
    }
}
