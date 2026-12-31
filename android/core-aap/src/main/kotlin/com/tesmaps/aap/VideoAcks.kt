package com.tesmaps.aap

/**
 * Decides when Android Auto gets the acknowledgement of a video frame. Android Auto sends at most [window] frames
 * without one, so this is the brake on its encoder.
 *
 * An acknowledgement waits for two things:
 * - with [flowControl], for the report that its frame left the phone;
 * - with a limit from [setMaxFps], for its turn.
 *
 * Reports carry a count and no frame number, so they are matched in the order of the frames. A wrong count must never
 * stop the video, because Android Auto waits without a time limit. So frames whose report is overdue are let go.
 *
 * All times are nanoseconds of one clock, given by the caller. Any thread may call.
 */
internal class VideoAcks(
    private val window: Int,
    private val flowControl: Boolean,
    /** Android Auto starts a frame only on a tick of its display. */
    sourceFps: Int = 60,
) {
    private val tickNs = 1_000_000_000L / sourceFps.coerceAtLeast(1)

    private var intervalNs = 0L // 0 = no limit
    private var nextAckAt = 0L
    private var heldSince = 0L
    private var lastMadeAt = 0L
    private var closeGapAt = 0L

    /** Acknowledgements that wait only for their turn. */
    private var ready = 0

    // Frames without a report, oldest first, in a ring.
    private val arrivedAt = LongArray(MAX_TRACKED)
    private val owesAck = BooleanArray(MAX_TRACKED)
    private var head = 0
    private var tracked = 0
    private var owed = 0 // How many of them still owe their acknowledgement.

    private var lastReportAt = 0L
    private var reportsFlowSince = 0L
    private var quietSince = 0L
    private var reportsWork = true

    // Whether Android Auto had to wait for a permit.
    private var fullSince = NEVER
    private var wasHeld = false
    private var releasedAt = 0L

    /** Frames that Android Auto counts as not acknowledged. */
    private val unacked: Int get() = owed + ready

    @Synchronized
    fun setMaxFps(fps: Int) {
        intervalNs = if (fps <= 0) 0 else 1_000_000_000L / fps
    }

    /**
     * [madeAt] is the frame's own time, on any clock: it is free of the delay on the way here.
     *
     * Returns true if Android Auto could not make this frame earlier, because the window was full for longer than two
     * frame times. A frame that comes long after its permit is late for another reason: the picture stood still.
     */
    @Synchronized
    fun onFrame(now: Long, madeAt: Long = now): Boolean {
        val afterHold = isHeld(now) || (wasHeld && now - releasedAt < ANSWER_NS)
        wasHeld = false
        track(now, madeAt)
        fullSince = if (unacked >= window) now else NEVER
        return afterHold
    }

    private fun isHeld(now: Long) = fullSince != NEVER && now - fullSince > 2 * maxOf(intervalNs, tickNs)

    /** Android Auto has a permit again. */
    private fun endHold(now: Long) {
        if (isHeld(now)) wasHeld = true
        if (fullSince != NEVER) releasedAt = now
        fullSince = NEVER
    }

    private fun track(now: Long, madeAt: Long) {
        heldSince = now
        keepOffTheTick(now, madeAt)
        // Android Auto stops waiting for its window after a while and sends a frame without a permit. Such a frame
        // gets no acknowledgement: it would add a permit for good, and the window would grow with every stall.
        val permitted = unacked < window
        if (!flowControl || !reportsWork) {
            if (permitted) ready++
            return
        }
        if (tracked == 0) {
            quietSince = now
            lastReportAt = now
        }
        if (tracked == MAX_TRACKED) release()
        val at = (head + tracked++) % MAX_TRACKED
        arrivedAt[at] = now
        owesAck[at] = permitted
        if (permitted) owed++
    }

    /**
     * An acknowledgement that arrives just before a tick one time and just after it the next makes the rhythm uneven,
     * for as long as the two clocks stay in step. Two frames that are too close show it. Half a tick is as far from
     * the edge as possible.
     */
    private fun keepOffTheTick(now: Long, madeAt: Long) {
        val gap = madeAt - lastMadeAt
        lastMadeAt = madeAt
        if (intervalNs == 0L || gap !in tickNs / 2..intervalNs - tickNs / 2) return
        // One such gap can also come from a thread that woke up late. At the edge they come in rows.
        val isRow = now - closeGapAt < 10 * intervalNs
        closeGapAt = if (isRow) 0 else now
        if (isRow) nextAckAt += tickNs / 2
    }

    /** The next [frames] frames left the phone, or never will. */
    @Synchronized
    fun onDelivered(frames: Int, now: Long) {
        if (!flowControl) return
        reportsWork = true
        if (now - lastReportAt > REPORT_GAP_NS) reportsFlowSince = now
        lastReportAt = now
        quietSince = now
        repeat(minOf(frames, tracked)) { release() }
        if (now - reportsFlowSince > REPORT_GAP_NS) releaseLost(now)
    }

    /** Newer frames are reported, so the report of a frame this old got lost. */
    private fun releaseLost(now: Long) {
        while (tracked > 0 && now - arrivedAt[head] > OVERDUE_NS) release()
    }

    /** When a frame that is overdue counts as lost: after a pause of the link, all reports come at once. */
    private fun lostAt(): Long =
        if (tracked > 0 && lastReportAt - arrivedAt[head] > OVERDUE_NS) lastReportAt + BURST_NS else Long.MAX_VALUE

    /** No reports will come for the frames so far: their client is gone. */
    @Synchronized
    fun releaseAll() {
        while (tracked > 0) release()
    }

    /** Forgets all frames, for a new stream, and returns how many acknowledgements the old one still gets. */
    @Synchronized
    fun reset(now: Long): Int {
        endHold(now)
        if (wasHeld) releasedAt = now // The first frame of the new stream still ends the freeze.
        releaseAll()
        return ready.also { ready = 0 }
    }

    /** How many acknowledgements to send now. */
    @Synchronized
    fun take(now: Long): Int {
        if (owed > 0 && now - quietSince >= OVERDUE_NS) {
            // One frame at a time: if the link is only slow, its queue must not fill up. If a report was lost, the
            // report of the next frame starts the flow again.
            quietSince = now
            oweNothingForOldest()
        }
        if (now >= lostAt()) releaseLost(now)
        if (tracked > 0 && now - lastReportAt >= GIVE_UP_NS) {
            reportsWork = false
            releaseAll()
        }
        if (ready == 0) return 0
        if (intervalNs == 0L) {
            endHold(now)
            return ready.also { ready = 0 }
        }
        if (now < turnAt()) return 0
        endHold(now)
        if (isSpare()) heldSince = now
        ready--
        // Keep to the grid for an even rhythm, but do not make up for a pause.
        nextAckAt = if (now - nextAckAt < intervalNs) nextAckAt + intervalNs else now + intervalNs
        return 1
    }

    /** When [take] may have something to send if nothing else happens until then, or [Long.MAX_VALUE]. */
    @Synchronized
    fun nextTakeAt(): Long = minOf(
        lostAt(),
        if (ready == 0) Long.MAX_VALUE else turnAt(),
        if (owed == 0) Long.MAX_VALUE else quietSince + OVERDUE_NS,
    )

    /**
     * With a limit, all but [PACED_WINDOW] permits stay here. Otherwise Android Auto collects a full window while the
     * picture stands still, and spends it at 60 fps when the picture moves again. They leave slowly while no frame
     * comes, in case Android Auto counts differently and waits for one of them.
     */
    private fun isSpare() = unacked <= window - PACED_WINDOW

    private fun turnAt(): Long = if (isSpare()) maxOf(nextAckAt, heldSince + OVERDUE_NS) else nextAckAt

    private fun release() {
        if (owesAck[head]) {
            owed--
            ready++
        }
        head = (head + 1) % MAX_TRACKED
        tracked--
    }

    private fun oweNothingForOldest() {
        var at = head
        while (!owesAck[at]) at = (at + 1) % MAX_TRACKED
        owesAck[at] = false
        owed--
        ready++
    }

    private companion object {
        const val MAX_TRACKED = 256
        const val PACED_WINDOW = 2
        /** Longer than nearly all stalls of the car's link. Android Auto reports an error only after many such waits. */
        const val OVERDUE_NS = 2_000_000_000L
        /** From a permit to the frame that it allows: a tick of the display, the encoder and the way here. */
        const val ANSWER_NS = 150_000_000L
        const val NEVER = Long.MIN_VALUE
        const val BURST_NS = 250_000_000L
        const val REPORT_GAP_NS = 500_000_000L
        /** Both servers drop a silent client after 20 s. If the client is still there, its reports are broken. */
        const val GIVE_UP_NS = 30_000_000_000L
    }
}
