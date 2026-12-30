package com.tesmaps.aap

import com.tesmaps.net.WireFormat
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The real session between a fake Android Auto that honours its window and a link that can go away. */
class AapFlowControlTest {

    /** Does what the app and its server do with a frame: a queue, a slow link, a report, a restart after a refusal. */
    private class Link(private val capacity: Int, @Volatile var latencyMs: Long, private val reports: Boolean = true) : AapSession.Listener {
        class Arrived(val index: Int, val isKeyframe: Boolean, val afterHold: Boolean, val atNs: Long, val ageMs: Double)
        private class Queued(val frame: ByteArray, val timestampUs: Long, val isKeyframe: Boolean, val atNs: Long)

        lateinit var session: AapSession
        val arrived = CopyOnWriteArrayList<Arrived>()
        @Volatile var refused = 0
        @Volatile var mostQueued = 0
        @Volatile var up = true
        @Volatile private var ended = false
        private val queue = LinkedBlockingQueue<Queued>()

        override fun onStatus(message: String) = Unit
        override fun onEnded(reason: String, byUser: Boolean) { ended = true }

        override fun onWireFrame(frame: ByteArray, timestampUs: Long, isKeyframe: Boolean) {
            if (queue.size >= capacity) {
                refused++
                session.onVideoDelivered(1)
                session.requestKeyframe()
                return
            }
            queue.add(Queued(frame, timestampUs, isKeyframe, System.nanoTime()))
            mostQueued = maxOf(mostQueued, queue.size)
        }

        private val carrier = Thread {
            var backAt = 0L
            while (!ended) {
                if (!up) {
                    Thread.sleep(1)
                    backAt = System.nanoTime()
                    continue
                }
                val next = queue.peek() ?: run { Thread.sleep(1); null } ?: continue
                val due = maxOf(next.atNs, backAt) + latencyMs * 1_000_000
                val wait = due - System.nanoTime()
                if (wait > 0) {
                    TimeUnit.NANOSECONDS.sleep(minOf(wait, 1_000_000))
                    continue
                }
                queue.poll()
                val now = System.nanoTime()
                val isAfterHold = next.frame[1].toInt() and WireFormat.FLAG_VIDEO_AFTER_HOLD != 0
                val picture = next.frame.copyOfRange(WireFormat.VIDEO_HEADER_SIZE, next.frame.size)
                arrived.add(Arrived(FakeAndroidAuto.indexOf(picture, next.isKeyframe), next.isKeyframe, isAfterHold, now, (now / 1_000 - next.timestampUs) / 1e3))
                if (reports) session.onVideoDelivered(1)
            }
        }.apply { isDaemon = true; start() }
    }

    private val open = ArrayList<() -> Unit>()

    @After
    fun close() = open.forEach { it() }

    private fun start(phone: FakeAndroidAuto, link: Link, flowControl: Boolean, maxFps: Int = 60, window: Int? = null): AapSession {
        val session = if (window == null) {
            AapSession(certificates.identity, AapVideoConfig(), link, port = phone.port, flowControl = flowControl)
        } else {
            AapSession(certificates.identity, AapVideoConfig(), link, port = phone.port, flowControl = flowControl, videoWindow = window)
        }
        link.session = session
        open.add {
            session.stop()
            phone.close()
        }
        session.setMaxFps(maxFps)
        session.start()
        waitUntil { link.arrived.size > 30 }
        return session
    }

    private fun waitUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "timed out" }
            Thread.sleep(5)
        }
    }

    /** Frames that Android Auto makes per second over [ms]. */
    private fun FakeAndroidAuto.rate(ms: Long): Double {
        val before = made.size
        val from = System.nanoTime()
        Thread.sleep(ms)
        return (made.size - before) / ((System.nanoTime() - from) / 1e9)
    }

    private fun assertUnbroken(link: Link) {
        val gaps = link.arrived.zipWithNext().filter { (a, b) -> !b.isKeyframe && b.index != a.index + 1 }
        assertTrue("every delta follows its predecessor", gaps.isEmpty())
    }

    private fun outage(waitLimitMs: Long?) {
        // Arrange
        val phone = FakeAndroidAuto(certificates.phoneTls, waitLimitMs = waitLimitMs)
        val link = Link(QUEUE, latencyMs = 40)
        start(phone, link, flowControl = true)

        // Act
        val madeBefore = phone.made.size
        link.up = false
        Thread.sleep(10_000)
        val madeDuring = phone.made.size - madeBefore
        val back = System.nanoTime()
        link.up = true
        waitUntil { link.arrived.last().ageMs < 80 && link.arrived.last().atNs > back }
        val freshAfterMs = (link.arrived.last().atNs - back) / 1e6
        val rateAfter = phone.rate(1_000)

        // Assert
        println("outage 10 s, wait limit $waitLimitMs: $madeDuring frames made in it, queue ${link.mostQueued}, fresh picture ${freshAfterMs.toInt()} ms after it, ${rateAfter.toInt()} fps then")
        assertEquals("refused frames", 0, link.refused)
        assertEquals("no restart of the video", 1, phone.streams.get())
        assertEquals("only the first keyframe", 1, link.arrived.count { it.isKeyframe })
        assertUnbroken(link)
        assertTrue("fresh after $freshAfterMs ms", freshAfterMs < 500)
        assertEquals(60.0, rateAfter, 6.0)
        assertTrue("the window did not grow: ${phone.permitsNow}", phone.permitsNow <= phone.maxUnacked + 2)
        // A phone that waits for ever sends the window and the safety frames. Any other keeps its own slow pace.
        val most = phone.maxUnacked + 1 + 5 + if (waitLimitMs == null) 0 else (10_000 / waitLimitMs).toInt()
        assertTrue("$madeDuring frames", madeDuring <= most)
    }

    @Test
    fun anOutageOfTenSecondsRefusesNothing() = outage(waitLimitMs = null)

    @Test
    fun anOutageOfTenSecondsRefusesNothingEvenIfThePhoneStopsWaiting() = outage(waitLimitMs = 125)

    @Test
    fun withoutFlowControlAnOutageRestartsTheVideoAsBefore() {
        val phone = FakeAndroidAuto(certificates.phoneTls)
        val link = Link(capacity = 60, latencyMs = 40)
        start(phone, link, flowControl = false)
        assertEquals(10, phone.maxUnacked)
        link.up = false
        val rate = phone.rate(3_000)
        assertTrue("$rate fps into a dead link", rate > 35)
        assertTrue(link.refused > 0)
        assertTrue(phone.streams.get() > 1)
    }

    @Test
    fun flowControlDoesNotSlowDownANormalLink() {
        for (latencyMs in listOf(15L, 60L, 100L)) {
            val phone = FakeAndroidAuto(certificates.phoneTls)
            val link = Link(QUEUE, latencyMs)
            start(phone, link, flowControl = true)
            assertEquals("fps with $latencyMs ms", 60.0, phone.rate(2_000), 3.0)
        }
    }

    @Test
    fun aLimitOfThirtyIsEvenAndNeedsNoRestart() {
        for (flowControl in listOf(false, true)) {
            // Arrange
            val phone = FakeAndroidAuto(certificates.phoneTls)
            val link = Link(QUEUE, latencyMs = 40)
            val session = start(phone, link, flowControl)

            // Act
            session.setMaxFps(30)
            Thread.sleep(500)
            val from = phone.made.size
            val rate = phone.rate(3_000)
            val gaps = phone.made.drop(from).zipWithNext { a, b -> b.tick - a.tick }
            session.setMaxFps(60)
            Thread.sleep(200)
            val rateAfter = phone.rate(1_000)

            // Assert
            println("limit 30, flow control $flowControl: %.1f fps, gaps %d to %d ticks, %d of %d uneven".format(rate, gaps.min(), gaps.max(), gaps.count { it != 2 }, gaps.size))
            assertEquals(30.0, rate, 1.0)
            assertTrue("$gaps", gaps.max() <= 3) // VideoAcksTest checks the rhythm, without the noise of a busy machine.
            assertEquals(60.0, rateAfter, 6.0)
            assertEquals(1, phone.streams.get())
            assertEquals(0, link.refused)
        }
    }

    @Test
    fun marksTheFirstFrameAfterAStall() {
        val phone = FakeAndroidAuto(certificates.phoneTls)
        val link = Link(QUEUE, latencyMs = 40)
        start(phone, link, flowControl = true)
        link.up = false
        Thread.sleep(1_000)
        val lastBefore = phone.made.size - 1
        link.up = true
        Thread.sleep(1_000)
        assertEquals(listOf(lastBefore + 1), link.arrived.filter { it.afterHold }.map { it.index })
    }

    @Test
    fun doesNotMarkAStillPictureOrASteadyLimit() {
        for (maxFps in listOf(60, 30)) {
            val phone = FakeAndroidAuto(certificates.phoneTls)
            val link = Link(QUEUE, latencyMs = 40)
            start(phone, link, flowControl = true, maxFps = maxFps)
            Thread.sleep(2_000)
            phone.moving = false
            Thread.sleep(1_000)
            val before = link.arrived.size
            phone.moving = true
            waitUntil { link.arrived.size > before + 30 }
            assertEquals("limit $maxFps", emptyList<Int>(), link.arrived.filter { it.afterHold }.map { it.index })
        }
    }

    @Test
    fun callsTheHookAfterEachReadAndClosesItWithTheSocket() {
        // Arrange
        val reads = AtomicInteger()
        val closed = AtomicInteger()
        val hook = object : AapSession.ReadHook {
            override fun afterRead() { reads.incrementAndGet() }
            override fun close() { closed.incrementAndGet() }
        }
        val phone = FakeAndroidAuto(certificates.phoneTls)
        val link = Link(QUEUE, latencyMs = 5)
        var hooked: Socket? = null
        val session = AapSession(certificates.identity, AapVideoConfig(), link, port = phone.port, readHook = { hooked = it; hook })
        link.session = session
        open.add { phone.close() }

        // Act
        session.start()
        waitUntil { link.arrived.size > 60 }
        val readsWhileOpen = reads.get()
        val closedWhileOpen = closed.get()
        session.stop()
        waitUntil { hooked!!.isClosed && closed.get() > 0 }

        // Assert
        assertTrue("$readsWhileOpen reads", readsWhileOpen >= 60)
        assertEquals(0, closedWhileOpen)
    }

    @Test
    fun lostReportsNeverStopTheVideoForGood() {
        // Arrange: a server that never reports.
        val phone = FakeAndroidAuto(certificates.phoneTls)
        val link = Link(QUEUE, latencyMs = 40, reports = false)
        val session = AapSession(certificates.identity, AapVideoConfig(), link, port = phone.port, flowControl = true)
        link.session = session
        open.add { session.stop(); phone.close() }
        session.start()
        waitUntil { phone.maxUnacked > 0 && phone.made.size == phone.maxUnacked }

        // Act
        val slow = phone.rate(5_000)
        session.releaseVideo() // The client left.
        waitUntil { phone.made.size >= 2 * phone.maxUnacked }

        // Assert
        assertTrue("$slow fps", slow in 0.3..1.0)
    }

    @Test
    fun aFocusCycleStartsWithAFullWindowWhileTheLinkIsDown() {
        // Arrange: the old stream filled the window and nothing moves.
        val phone = FakeAndroidAuto(certificates.phoneTls)
        val link = Link(QUEUE, latencyMs = 40)
        val session = start(phone, link, flowControl = true)
        link.up = false
        waitUntil { phone.permitsNow == 0 }
        val before = phone.made.size

        // Act
        session.requestKeyframe()
        waitUntil { phone.made.size >= before + 8 }

        // Assert
        assertEquals(2, phone.streams.get())
        link.up = true
        assertEquals(60.0, phone.rate(2_000), 6.0)
        assertUnbroken(link)
    }

    companion object {
        /** The size of the send queues, here and in the native library. */
        private const val QUEUE = 180

        @ClassRule @JvmField
        val folder = TemporaryFolder()
        private lateinit var certificates: TestCertificates

        @BeforeClass @JvmStatic
        fun makeCertificates() {
            certificates = TestCertificates(folder.root)
        }
    }
}
