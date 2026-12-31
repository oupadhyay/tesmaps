package com.tesmaps.app

import com.tesmaps.telemetry.DurationStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class VideoCreditsTest {
    private class Producer : VideoProducer {
        val returned = AtomicInteger()
        override fun onVideoDelivered(frames: Int) {
            returned.addAndGet(frames)
        }
    }

    private var flow = true
    private var nowMs = 0L
    private val times = DurationStats()
    private val credits = VideoCredits({ flow }, times) { nowMs * 1_000_000 }
    private val first = Producer()
    private val second = Producer()

    private fun send(producer: VideoProducer, frames: Int) = repeat(frames) { credits.onSending(producer) }

    @Test
    fun aProducerWaitsUntilItsFrameLeftThePhone() {
        send(first, 3)
        nowMs = 40
        assertEquals(0, first.returned.get())
        credits.onDelivered(2)
        assertEquals(2, first.returned.get())
        assertEquals(1, credits.inFlight)
        assertEquals(40.0, times.drain()!!.p50, 0.01)
    }

    @Test
    fun withoutFlowControlAProducerNeverWaits() {
        flow = false
        send(first, 5)
        assertEquals(5, first.returned.get())
        credits.onDelivered(5)
        assertEquals(5, first.returned.get()) // Not twice.
    }

    @Test
    fun switchingFlowControlKeepsTheCountRight() {
        send(first, 2)
        flow = false
        send(first, 2)
        flow = true
        send(first, 2)
        assertEquals(2, first.returned.get())
        credits.onDelivered(6)
        assertEquals(6, first.returned.get())
    }

    @Test
    fun aRestartedSourceGetsNoCreditForOldFrames() {
        send(first, 4)
        send(second, 2)
        credits.onDelivered(4)
        assertEquals(0, second.returned.get())
        credits.onDelivered(1)
        assertEquals(4, first.returned.get())
        assertEquals(1, second.returned.get())
    }

    @Test
    fun aLinkChangeGivesEverythingBackAndLateReportsDoNotCount() {
        send(first, 7)
        credits.onLinkChanged()
        assertEquals(7, first.returned.get())
        credits.onDelivered(3)
        assertEquals(7, first.returned.get())
        assertEquals(0, credits.inFlight)
    }

    @Test
    fun aRefusedFrameComesBackAtOnceAndTheOthersStay() {
        send(first, 3)
        credits.onRefused(first)
        assertEquals(1, first.returned.get())
        assertEquals(2, credits.inFlight)
        credits.onLinkChanged()
        credits.onRefused(first) // The link changed while the frame was being sent.
        assertEquals(3, first.returned.get())
    }

    @Test
    fun aLostReportDoesNotStopThePictureForEver() {
        credits.onDelivered(0) // This link reports.
        send(first, 10)
        assertFalse(credits.onCarAlive())
        nowMs = 2_000; assertFalse(credits.onCarAlive())
        nowMs = 4_000; assertTrue(credits.onCarAlive())
        assertEquals(10, first.returned.get())
        send(first, 1)
        assertEquals(10, first.returned.get()) // Flow control goes on.
    }

    @Test
    fun oneLostReportAmongOthersIsPutRightInAStillPictureWithoutAnAlarm() {
        send(first, 2)
        credits.onDelivered(1) // The report of the other frame got lost.
        send(first, 1)
        credits.onDelivered(1)
        assertEquals(1, credits.inFlight)
        assertFalse(credits.onCarAlive())
        nowMs = 4_000; assertFalse(credits.onCarAlive())
        assertEquals(0, credits.inFlight)
        assertEquals(3, first.returned.get())
        send(first, 1)
        assertEquals(3, first.returned.get()) // Flow control goes on.
    }

    @Test
    fun aLinkWithoutReportsRunsWithoutFlowControl() {
        send(first, 10)
        credits.onCarAlive(); nowMs = 4_000; credits.onCarAlive()
        send(first, 1)
        assertEquals(11, first.returned.get())
        credits.onLinkChanged()
        send(first, 1)
        assertEquals(12, first.returned.get())
        credits.onDelivered(1) // It does report after all.
        send(first, 1)
        assertEquals(12, first.returned.get())
    }

    @Test
    fun anOutageIsNotAStall() {
        credits.onCarAlive()
        send(first, 10)
        nowMs = 9_000 // Nothing came from the car. After it, two pings arrive together.
        assertFalse(credits.onCarAlive())
        assertFalse(credits.onCarAlive())
        credits.onDelivered(10)
        send(first, 10)
        nowMs = 11_000; assertFalse(credits.onCarAlive())
        assertEquals(10, first.returned.get())
    }

    @Test
    fun moreFramesThanItRemembersStillComeBackOnce() {
        send(first, VideoCredits.CAPACITY + 5)
        assertEquals(5, first.returned.get())
        credits.onLinkChanged()
        assertEquals(VideoCredits.CAPACITY + 5, first.returned.get())
    }

    @Test
    fun everyFrameComesBackOnceWhileLinksChangeAndReportsArrive() {
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        val reports = thread { while (!stop.get()) credits.onDelivered(2) }
        val links = thread { while (!stop.get()) { credits.onLinkChanged(); credits.onCarAlive() } }
        repeat(200_000) {
            credits.onSending(first)
            if (it % 7 == 0) credits.onRefused(first)
        }
        stop.set(true); reports.join(); links.join()
        credits.onLinkChanged()
        assertEquals(200_000, first.returned.get())
    }
}
