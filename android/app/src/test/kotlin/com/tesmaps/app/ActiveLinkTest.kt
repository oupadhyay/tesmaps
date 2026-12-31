package com.tesmaps.app

import com.tesmaps.net.TransportMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ActiveLinkTest {
    private var nowMs = 0L
    private val credits = VideoCredits({ true }) { nowMs * 1_000_000 }
    private val active = ActiveLink { credits }
    private val events = mutableListOf<String>()
    private var returned = 0
    private val producer = VideoProducer { returned += it }

    private inner class Listener(private val link: TransportMode) : LinkListener(link, active, log = {}) {
        override fun onCarConnected(remoteAddr: String) { events += "${link.id} on" }
        override fun onCarGone(reason: String) { events += "${link.id} off" }
        override fun onControlMessage(jsonUtf8: ByteArray) = Unit
        override fun onTouchEvent(touchBytes: ByteArray) = Unit
        override fun onServerError(message: String) = Unit
    }

    private val udp = Listener(TransportMode.WEBTRANSPORT)
    private val tcp = Listener(TransportMode.WEBSOCKET)

    private fun send(accepted: Boolean = true) = active.send(producer) { accepted }

    @Test
    fun aReportOfTheLinkInUseGivesTheFrameBack() {
        udp.onClientConnected("car")
        assertTrue(send())
        assertEquals(0, returned)
        udp.onVideoDelivered(1)
        assertEquals(1, returned)
    }

    @Test
    fun afterASwitchOnlyTheNewLinkCounts() {
        udp.onClientConnected("car")
        send()
        tcp.onClientConnected("car")
        assertEquals(1, returned) // Nobody reports the frame of the old link any more.
        send()
        udp.onVideoDelivered(1)
        assertEquals(1, returned)
        udp.onClientDisconnected("timed out")
        assertEquals(TransportMode.WEBSOCKET, active.mode)
        assertEquals(1, returned)
        tcp.onVideoDelivered(1)
        assertEquals(2, returned)
        tcp.onClientDisconnected("closed")
        assertEquals(null, active.mode)
        assertEquals(listOf("wt on", "ws on", "ws off"), events)
    }

    @Test
    fun aDisconnectGivesAllFramesBack() {
        udp.onClientConnected("car")
        repeat(3) { send() }
        udp.onClientDisconnected("closed")
        assertEquals(3, returned)
    }

    @Test
    fun aFrameThatDoesNotGoOutComesBackAtOnce() {
        assertFalse(send()) // No car.
        assertEquals(1, returned)
        udp.onClientConnected("car")
        assertFalse(send(accepted = false))
        assertEquals(2, returned)
        assertEquals(0, credits.inFlight)
    }

    @Test
    fun framesGoToTheLinkInUse() {
        val used = mutableListOf<TransportMode>()
        udp.onClientConnected("car")
        active.send(producer) { used.add(it) }
        tcp.onClientConnected("car")
        active.send(producer) { used.add(it) }
        assertEquals(listOf(TransportMode.WEBTRANSPORT, TransportMode.WEBSOCKET), used)
    }

    @Test
    fun aPingOnTheOldLinkSaysNothingAboutTheNewOne() {
        tcp.onClientConnected("car")
        send()
        repeat(3) { assertFalse(active.onCarAlive(TransportMode.WEBTRANSPORT)); nowMs += 2_000 }
        assertEquals(0, returned)
        assertFalse(active.onCarAlive(TransportMode.WEBSOCKET))
        nowMs += 4_000
        assertTrue(active.onCarAlive(TransportMode.WEBSOCKET))
        assertEquals(1, returned)
    }
}
