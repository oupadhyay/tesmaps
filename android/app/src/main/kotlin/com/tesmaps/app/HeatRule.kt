package com.tesmaps.app

/**
 * Decides whether 30 instead of 60 frames per second would keep the phone out of thermal level 3 (severe), where
 * Android Auto falls to 30 by its own rule and other apps suffer too.
 *
 * It asks for 30 only while the phone is at level 2 and the trend of the last minutes reaches level 3 within
 * [AHEAD_MS], or at level 3 itself, where 30 costs nothing. It lets go once the phone has been clearly cooler for
 * [COOL_MS]. There is no step between: on a 60 Hz screen, 45 or 40 show some frames twice as long as others.
 *
 * The drives so far do not show that 30 helps: on 2026-12-28 the phone stayed at level 3 for 63 minutes at 29 fps.
 * So the app only watches this rule and logs it, unless [Tuning.heatCap] is on.
 */
class HeatRule {
    private class Reading(val atMs: Long, val headroom: Float)

    private val readings = ArrayDeque<Reading>()
    private var coolSinceMs: Long? = null

    /** What the rule asks for now. */
    var fps = FULL
        private set

    /** [headroom] is 1.0 at the start of level 3, or NaN if Android does not say. Call about every 30 s. */
    fun update(nowMs: Long, status: Int, headroom: Float): Int {
        val near = status >= SEVERE || (status == MODERATE && forecast(nowMs, headroom) >= 1f)
        if (near) {
            coolSinceMs = null
            fps = REDUCED
        } else if (fps == REDUCED) {
            val cool = status < MODERATE || (status == MODERATE && headroom < LET_GO_BELOW)
            val since = coolSinceMs ?: nowMs
            coolSinceMs = if (cool) since else null
            if (cool && nowMs - since >= COOL_MS) {
                coolSinceMs = null
                fps = FULL
            }
        }
        return fps
    }

    /** The headroom [AHEAD_MS] from now if the trend goes on. NaN without enough readings, which compares as "not near". */
    private fun forecast(nowMs: Long, headroom: Float): Float {
        if (headroom.isNaN()) return Float.NaN
        readings.addLast(Reading(nowMs, headroom))
        while (nowMs - readings.first().atMs > TREND_MS) readings.removeFirst()
        val first = readings.first()
        val spanMs = nowMs - first.atMs
        if (headroom >= 1f) return headroom
        if (spanMs < TREND_MS / 2) return Float.NaN
        return headroom + (headroom - first.headroom) * AHEAD_MS / spanMs
    }

    companion object {
        const val FULL = 60
        const val REDUCED = 30
        const val INTERVAL_MS = 30_000L
        private const val MODERATE = 2
        private const val SEVERE = 3
        private const val TREND_MS = 4 * 60_000L
        private const val AHEAD_MS = 3 * 60_000L
        private const val COOL_MS = 3 * 60_000L
        /** Android spreads 30 °C over 0 to 1, so this is 2.1 °C below level 3. */
        private const val LET_GO_BELOW = 0.93f
    }
}
