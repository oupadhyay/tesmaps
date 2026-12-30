package com.tesmaps.aap

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rules of [VideoAcks] with a clock that the test turns. */
class VideoAcksTest {
    private val ms = 1_000_000L
    private val s = 1_000 * ms
    private var now = 1_000 * s

    @Test
    fun withoutFlowControlEveryFrameIsAcknowledgedAtOnce() {
        val acks = VideoAcks(window = 10, flowControl = false)
        repeat(100) {
            acks.onFrame(now)
            assertEquals(1, acks.take(now))
            assertEquals(Long.MAX_VALUE, acks.nextTakeAt())
            now += 1 * ms
        }
    }

    @Test
    fun aFrameWaitsForItsReport() {
        val acks = VideoAcks(window = 8, flowControl = true)
        repeat(5) { acks.onFrame(now) }
        assertEquals(0, acks.take(now))
        now += 50 * ms
        acks.onDelivered(3, now)
        assertEquals(3, acks.take(now))
        acks.onDelivered(10, now) // Reports of frames that nobody knows must not count for later ones.
        assertEquals(2, acks.take(now))
        acks.onFrame(now)
        assertEquals(0, acks.take(now))
    }

    @Test
    fun aFrameBeyondTheWindowGetsNoAcknowledgement() {
        val acks = VideoAcks(window = 8, flowControl = true)
        repeat(20) { acks.onFrame(now) }
        acks.onDelivered(20, now)
        assertEquals(8, acks.take(now))
    }

    @Test
    fun aLostReportCostsOneFrameAtATimeAndIsForgottenOnceReportsFlow() {
        // Arrange: the reports of a whole window get lost.
        val acks = VideoAcks(window = 8, flowControl = true)
        repeat(8) { acks.onFrame(now) }

        // Act and assert: nothing for 2 s, then one.
        now += 1_999 * ms
        assertEquals(0, acks.take(now))
        assertEquals(now + 1 * ms, acks.nextTakeAt())
        now += 1 * ms
        assertEquals(1, acks.take(now))
        assertEquals(0, acks.take(now))

        // Its report arrives, and no other one: the window was not delayed, its reports are lost.
        acks.onFrame(now)
        now += 50 * ms
        acks.onDelivered(1, now)
        assertEquals(0, acks.take(now))
        assertEquals(now + 250 * ms, acks.nextTakeAt())
        now += 250 * ms
        assertEquals(8 - 1, acks.take(now)) // The eighth one was acknowledged above.
        repeat(7) { acks.onFrame(now) }
    }

    @Test
    fun flowControlEndsIfReportsNeverComeAndReturnsWithTheFirstOne() {
        val acks = VideoAcks(window = 8, flowControl = true)
        repeat(8) { acks.onFrame(now) }
        var sent = 0
        repeat(31) {
            now += 1 * s
            sent += acks.take(now)
        }
        assertEquals(8, sent)
        acks.onFrame(now)
        assertEquals("no report was needed", 1, acks.take(now))

        acks.onDelivered(1, now)
        acks.onFrame(now)
        assertEquals(0, acks.take(now))
    }

    @Test
    fun marksOnlyTheFrameThatHadToWaitForItsPermit() {
        val acks = VideoAcks(window = 8, flowControl = true)
        fun report(frames: Int) {
            acks.onDelivered(frames, now)
            acks.take(now)
        }

        // The window is full for 1 s: the next frame ends a freeze, and the one after it does not.
        assertTrue((1..8).none { acks.onFrame(now) })
        now += 1 * s
        report(8)
        now += 30 * ms
        assertEquals(listOf(true, false), List(2) { acks.onFrame(now) })

        // Full for two frame times: that is no freeze.
        repeat(6) { acks.onFrame(now) }
        now += 33 * ms
        report(8)
        now += 17 * ms
        assertEquals(false, acks.onFrame(now))

        // Full for 1 s, and then the picture stood still.
        repeat(7) { acks.onFrame(now) }
        now += 1 * s
        report(8)
        now += 1 * s
        assertEquals(false, acks.onFrame(now))

        // Android Auto stopped waiting, so each of its frames came late.
        repeat(7) { acks.onFrame(now) }
        assertEquals(listOf(true, true), List(2) { now += 125 * ms; acks.onFrame(now) })

        // The video restarts while the window is full.
        now += 1 * s
        acks.reset(now)
        now += 400 * ms
        acks.reset(now)
        assertEquals(true, acks.onFrame(now))
    }

    @Test
    fun aNewStreamStartsWithNothingOwed() {
        val acks = VideoAcks(window = 8, flowControl = true)
        repeat(8) { acks.onFrame(now) }
        assertEquals(8, acks.reset(now))
        assertEquals(0, acks.take(now))
        assertEquals(Long.MAX_VALUE, acks.nextTakeAt())
    }

    @Test
    fun theLimitKeepsAnEvenRhythm() {
        for (flowControl in listOf(false, true)) {
            // Arrange: Android Auto sends a frame as soon as it has a permit.
            val acks = VideoAcks(window = 10, flowControl = flowControl).apply { setMaxFps(30) }
            repeat(10) { acks.onFrame(now) }
            acks.onDelivered(10, now)

            // Act
            val sentAt = ArrayList<Long>()
            repeat(3_000) {
                now += 1 * ms
                repeat(acks.take(now)) {
                    sentAt.add(now)
                    acks.onFrame(now)
                    acks.onDelivered(1, now)
                }
            }

            // Assert
            assertEquals(90.0, sentAt.size.toDouble(), 1.0)
            val gaps = sentAt.zipWithNext { a, b -> (b - a) / ms }
            assertTrue("$gaps", gaps.all { it in 33..34 })
        }
    }

    @Test
    fun theLimitDoesNotDelayASlowSource() {
        val acks = VideoAcks(window = 10, flowControl = false).apply { setMaxFps(30) }
        repeat(8) { acks.onFrame(now) } // Beyond the part of the window that a limit holds back.
        repeat(50) {
            now += 100 * ms
            acks.onFrame(now)
            assertEquals(1, acks.take(now))
        }
    }

    @Test
    fun theRhythmStaysEvenNextToATickOfTheDisplay() {
        // Arrange: the display runs 0.05 % fast, so the acknowledgements drift over its ticks, and they arrive 1 to 3 ms late.
        val acks = VideoAcks(window = 10, flowControl = false).apply { setMaxFps(30) }
        val random = java.util.Random(1)
        val tick = s * 100 / 6_003
        var permits = 2
        val frames = ArrayList<Long>()
        repeat(8) { acks.onFrame(now) }
        val onTheWay = ArrayDeque<Long>()

        // Act: 60 s in steps of 0.1 ms.
        var nextTick = now + tick
        repeat(600_000) {
            now += ms / 10
            repeat(acks.take(now)) { onTheWay.add(now + ms + random.nextInt(2_000_000)) }
            while (onTheWay.isNotEmpty() && onTheWay.first() <= now) { onTheWay.removeFirst(); permits++ }
            if (now >= nextTick) {
                nextTick += tick
                if (permits > 0) {
                    permits--
                    frames.add(now)
                    acks.onFrame(now)
                }
            }
        }

        // Assert
        val uneven = frames.zipWithNext { a, b -> (b - a) / 1e6 }.drop(10).count { it !in 30.0..37.0 }
        assertEquals(1_800.0, frames.size.toDouble(), 5.0)
        println("30 fps next to a tick: $uneven of ${frames.size} gaps uneven")
        assertTrue("$uneven uneven gaps, 43 without the shift", uneven <= 15)
    }

    @Test
    fun aStillPictureDoesNotCollectPermitsUnderALimit() {
        val acks = VideoAcks(window = 10, flowControl = false).apply { setMaxFps(30) }
        repeat(10) { acks.onFrame(now) }
        var sent = 0
        repeat(1_500) {
            now += 1 * ms
            sent += acks.take(now)
        }
        assertEquals("two frames may start at once", 2, sent)
        acks.setMaxFps(0)
        assertEquals("without the limit the window is full again", 8, acks.take(now))
    }
}
