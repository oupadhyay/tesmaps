package com.tesmaps.app

import org.junit.Assume.assumeTrue
import org.junit.Test

/** What the bookkeeping adds to each frame. Runs only with `TESMAPS_BENCH=1`. */
class VideoCreditsBench {
    @Test
    fun costOfAFrame() {
        assumeTrue(System.getenv("TESMAPS_BENCH") == "1")
        var returned = 0L
        val credits = VideoCredits({ true })
        val producer = VideoProducer { returned += it }
        val meter = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val allocated = Class.forName("com.sun.management.ThreadMXBean").getMethod("getThreadAllocatedBytes", Long::class.java)
        val bytes = { allocated.invoke(meter, Thread.currentThread().id) as Long }
        repeat(5) { round ->
            val startBytes = bytes()
            val start = System.nanoTime()
            repeat(FRAMES) {
                credits.onSending(producer)
                credits.onDelivered(1)
            }
            val ns = System.nanoTime() - start
            if (round == 4) println("CREDITS: %d ns, %.2f B per frame".format(ns / FRAMES, (bytes() - startBytes).toDouble() / FRAMES))
        }
        check(returned == 5L * FRAMES)
    }

    private companion object {
        const val FRAMES = 1_000_000
    }
}
