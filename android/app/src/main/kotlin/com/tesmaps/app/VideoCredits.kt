package com.tesmaps.app

import com.tesmaps.telemetry.DurationStats

/** Made a frame and may wait until it has left the phone. One for each Android Auto session. */
fun interface VideoProducer {
    fun onVideoDelivered(frames: Int)
}

/**
 * Remembers who made each frame that is on its way to the car, so that every producer gets back exactly the frames it
 * made: also when the car changes its connection or Android Auto restarts while frames are in flight.
 *
 * With flow control off (`Flag.FLOW` off), a producer gets each frame back at once (0.4.1 behavior).
 *
 * One thread at a time sends frames. Reports and connection changes can come from any thread.
 */
class VideoCredits(
    private val flowControl: () -> Boolean,
    /** Gets the time from [onSending] to the report. */
    private val deliveryTimes: DurationStats = DurationStats(),
    private val nowNs: () -> Long = System::nanoTime,
) {
    // A ring, oldest frame at [head]. A null owner has its frame back already.
    private val owners = arrayOfNulls<VideoProducer>(CAPACITY)
    private val sentAtNs = LongArray(CAPACITY)
    private var head = 0
    private var count = 0

    /** Counts frames that left the ring, so it names the oldest one in it. */
    private var removed = 0L
    private var watchedFrame = -1L
    private var watchedSinceNs = 0L

    /** Set after a stall without any report: this link does not report, so waiting for it would stop the picture. */
    private var reportsMissing = false
    private var reportSeen = false
    private var reportSinceLastFrame = false

    val inFlight: Int @Synchronized get() = count

    /** Before the frame goes to the network, because its report can come before the call that sends it returns. */
    fun onSending(producer: VideoProducer) {
        val oldest: VideoProducer?
        val atOnce: Boolean
        synchronized(this) {
            oldest = if (count == CAPACITY) removeOldest() else null
            atOnce = !flowControl() || reportsMissing
            val slot = (head + count++) % CAPACITY
            owners[slot] = if (atOnce) null else producer
            sentAtNs[slot] = nowNs()
            reportSinceLastFrame = false
        }
        oldest?.onVideoDelivered(1)
        if (atOnce) producer.onVideoDelivered(1)
    }

    /** The network did not take the frame of the last [onSending]. */
    fun onRefused(producer: VideoProducer) {
        synchronized(this) {
            if (count == 0) return // The connection changed in between, which gave everything back.
            val slot = (head + count - 1) % CAPACITY
            val owner = owners[slot]
            if (owner != null && owner !== producer) return
            owners[slot] = null
            count--
            if (count == 0) removed++ // The next frame is another one for [onCarAlive].
            if (owner == null) return
        }
        producer.onVideoDelivered(1)
    }

    /** The network reports that the [frames] oldest frames left the phone. */
    fun onDelivered(frames: Int) {
        synchronized(this) {
            reportSeen = true
            reportSinceLastFrame = true
            reportsMissing = false
        }
        giveBack(frames, measure = true)
    }

    /** The car connected, left or changed its link. Nobody reports the frames of the old connection any more. */
    fun onLinkChanged() {
        giveBack(Int.MAX_VALUE, measure = false)
        synchronized(this) { reportSeen = false }
    }

    /**
     * Call when the car says something, which it does every 2 s. A car that is there while the same frame waits for
     * [STALL_MS] means that a report got lost, so this gives everything back.
     *
     * Returns true if the reports stopped. If one came after the newest frame, they work and only a single one got lost
     * earlier: since then each report counted for the frame before its own, which nobody notices until the picture
     * stands still.
     */
    fun onCarAlive(): Boolean {
        val stopped: Boolean
        synchronized(this) {
            val now = nowNs()
            if (count == 0 || watchedFrame != removed) {
                watchedFrame = if (count == 0) -1 else removed
                watchedSinceNs = now
                return false
            }
            if (now - watchedSinceNs < STALL_MS * 1_000_000) return false
            watchedFrame = -1
            stopped = !reportSinceLastFrame
            if (!reportSeen) reportsMissing = true
        }
        giveBack(Int.MAX_VALUE, measure = false)
        return stopped
    }

    /** Calls the producers outside the lock: they may write to a socket. */
    private fun giveBack(frames: Int, measure: Boolean) {
        var left = frames
        while (left > 0) {
            var owner: VideoProducer? = null
            var run = 0
            synchronized(this) {
                if (count == 0) return
                owner = owners[head]
                while (run < left && count > 0 && owners[head] === owner) {
                    if (measure) deliveryTimes.add((nowNs() - sentAtNs[head]) / 1_000_000.0)
                    removeOldest()
                    run++
                }
            }
            left -= run
            owner?.onVideoDelivered(run)
        }
    }

    private fun removeOldest(): VideoProducer? {
        val owner = owners[head]
        owners[head] = null
        head = (head + 1) % CAPACITY
        count--
        removed++
        return owner
    }

    companion object {
        /**
         * More than the send queues hold (180 frames), or a long outage would give frames back too early. Without flow
         * control the oldest frames then only lose their measurement.
         */
        const val CAPACITY = 256
        const val STALL_MS = 3_000L
    }
}
