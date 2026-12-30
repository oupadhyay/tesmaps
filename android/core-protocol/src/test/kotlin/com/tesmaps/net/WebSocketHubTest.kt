package com.tesmaps.net

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger

class WebSocketHubTest {

    private val events = LinkedBlockingQueue<String>()
    private val delivered = AtomicInteger()
    private val hub = WebSocketHub(
        object : ClientCallback {
            override fun onClientConnected(remoteAddr: String) { events.add("connected") }
            override fun onClientDisconnected(reason: String) { events.add("disconnected: $reason") }
            override fun onControlMessage(jsonUtf8: ByteArray) { events.add("json ${jsonUtf8.size}") }
            override fun onTouchEvent(touchBytes: ByteArray) { events.add("touch ${touchBytes.size}") }
            override fun onVideoDelivered(frames: Int) { delivered.addAndGet(frames) }
        },
    ) { WebSocketHub.authToken("TESMAPS1") }
    private val server = LocalWebServer(webSockets = hub) { null }

    private class Client : WebSocket.Listener {
        val received = LinkedBlockingQueue<ByteArray>()
        val closeCodes = LinkedBlockingQueue<Int>()
        private var partial = ByteArray(0)
        override fun onClose(ws: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            closeCodes.add(statusCode)
            return null
        }
        override fun onBinary(ws: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
            partial += ByteArray(data.remaining()).also(data::get)
            if (last) {
                received.add(partial)
                partial = ByteArray(0)
            }
            ws.request(1)
            return null
        }
    }

    @Before
    fun start() = server.serve(ServerSocket(0, 50, InetAddress.getLoopbackAddress()))

    @After
    fun stop() = server.stop()

    private fun connect(client: Client, secret: String): WebSocket = HttpClient.newHttpClient().newWebSocketBuilder()
        .buildAsync(URI("ws://127.0.0.1:${server.port}/ws?auth=${WebSocketHub.authToken(secret)}"), client)
        .get(5, SECONDS)

    private fun nextEvent(): String? = events.poll(5, SECONDS)

    @Test
    fun saysWhetherAPairingCodeIsRight() {
        fun check(query: String) = URI("http://127.0.0.1:${server.port}/code.json$query").toURL().readText()
        assertEquals("""{"ok":true}""", check("?auth=${WebSocketHub.authToken("tesm-aps1")}"))
        assertEquals("""{"ok":false}""", check("?auth=${WebSocketHub.authToken("OTHER")}"))
        assertEquals("""{"ok":false}""", check(""))
    }

    @Test
    fun carriesEveryPayloadTypeBothWays() {
        val client = Client()
        val ws = connect(client, "tesm-aps1")
        assertEquals("connected", nextEvent())

        // One payload for each WebSocket length format.
        for (size in listOf(60, 5_000, 200_000)) {
            val frame = ByteArray(size) { it.toByte() }.also { it[0] = 1; it[1] = (WireFormat.FLAG_VIDEO_KEYFRAME or WireFormat.FLAG_VIDEO_AFTER_HOLD).toByte() }
            assertTrue(hub.sendVideo(frame, true))
            assertArrayEquals(frame, client.received.poll(5, SECONDS))
        }
        assertTrue(hub.sendControl("{}".toByteArray()))
        assertArrayEquals("{}".toByteArray(), client.received.poll(5, SECONDS))

        ws.sendBinary(ByteBuffer.wrap("{\"a\":1}".toByteArray()), true).get(5, SECONDS)
        assertEquals("json 7", nextEvent())
        val large = ByteArray(70_000).also { it[0] = 0x10 }
        ws.sendBinary(ByteBuffer.wrap(large, 0, 300), false).get(5, SECONDS)
        ws.sendBinary(ByteBuffer.wrap(large, 300, 69_700), true).get(5, SECONDS)
        assertEquals("touch 70000", nextEvent())

        ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, SECONDS)
        assertEquals("disconnected: closed by client", nextEvent())
        assertFalse(hub.sendVideo(ByteArray(20), true))
    }

    @Test
    fun refusesAWrongPairingCode() {
        assertTrue(runCatching { connect(Client(), "WRONG234") }.isFailure)
        assertNull(events.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    @Test
    fun aNewClientReplacesTheOldOne() {
        val first = Client()
        connect(first, "TESMAPS1")
        assertEquals("connected", nextEvent())
        val second = Client()
        connect(second, "TESMAPS1")
        assertEquals("disconnected: replaced by new client", nextEvent())
        assertEquals("connected", nextEvent())
        assertTrue(hub.sendControl("{}".toByteArray()))
        assertEquals(2, second.received.poll(5, SECONDS)?.size)
        assertEquals(WebSocketHub.CLOSE_REPLACED, first.closeCodes.poll(5, SECONDS))
        // The old reader must not report the new client as gone.
        assertNull(events.poll(300, java.util.concurrent.TimeUnit.MILLISECONDS))
    }

    /** A page behind a link that carries nothing until the test reads. */
    private fun connectWithoutReading(): Socket {
        val socket = Socket()
        socket.receiveBufferSize = 4 * 1024
        socket.connect(java.net.InetSocketAddress("127.0.0.1", server.port))
        socket.getOutputStream().write(
            ("GET /ws?auth=${WebSocketHub.authToken("TESMAPS1")} HTTP/1.1\r\nUpgrade: websocket\r\n" +
                "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: abc\r\n\r\n").toByteArray(),
        )
        assertEquals("connected", nextEvent())
        return socket
    }

    private fun waitForDelivered(count: Int) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (delivered.get() < count && System.nanoTime() < deadline) Thread.sleep(5)
        Thread.sleep(50) // Time for one too many.
        assertEquals(count, delivered.get())
    }

    @Test
    fun reportsEachAcceptedFrameOnceAndOnlyAfterItLeft() {
        connectWithoutReading().use { page ->
            // Act: one second of video into a dead link.
            repeat(60) { assertTrue(hub.sendVideo(ByteArray(15_000), it == 0)) }
            Thread.sleep(300)

            // Assert: only what the page's socket and 64 KB on this side hold has left.
            val early = delivered.get()
            val room = (page.receiveBufferSize + 64 * 1024) / 15_000
            assertTrue("$early frames reported, room for $room", early in 1..room + 1)

            // A keyframe goes in and all frames come out once the link is back.
            assertTrue(hub.sendVideo(ByteArray(200_000), true))
            assertEquals(early, delivered.get())
            page.soTimeout = 5_000
            val input = DataInputStream(page.getInputStream().buffered())
            while (input.readLine().isNotEmpty()) Unit
            repeat(60) { input.skipBytes(4); input.readFully(ByteArray(15_000)) }
            waitForDelivered(61)
        }
    }

    @Test
    fun reportsFramesThatAKeyframeEvicts() {
        connectWithoutReading().use {
            // Arrange: a full queue behind a dead link, which has refused a frame.
            var accepted = 0
            while (hub.sendVideo(ByteArray(15_000), accepted == 0)) accepted++
            Thread.sleep(100)
            val before = delivered.get()

            // Act
            assertTrue(hub.sendVideo(ByteArray(15_000), true))

            // Assert: the deltas in the queue are given up. The frame that is being written is not.
            assertTrue("${delivered.get() - before} of $accepted", delivered.get() - before in accepted - before - 2..accepted - before)
        }
    }

    @Test
    fun authTokenMatchesTheWebClient() = assertEquals(
        "109079626ba0ba8046977db0decd7fdf299a5d35f4e04fe1f7dcbb6c5c671c73",
        WebSocketHub.authToken(" tesm-aps1 "),
    )

    @Test
    fun backlogKeepsEarlierKeyframes() {
        // The same cases as in the tests of `VideoQueue` in the native library.
        val backlog = VideoBacklog(4)
        assertTrue(backlog.offer(byteArrayOf(10), true))
        for (i in 11..13) assertTrue(backlog.offer(byteArrayOf(i.toByte()), false))
        assertTrue(backlog.offer(byteArrayOf(20), true))
        assertEquals(2, backlog.size)
        for (i in 21..23) assertTrue(backlog.offer(byteArrayOf(i.toByte()), true))
        assertEquals("only keyframes: the oldest one goes", listOf<Byte>(20, 21, 22, 23), List(4) { backlog.poll()!![0] })
        assertNull(backlog.poll())
    }

    @Test
    fun backlogSendsNoDeltaAfterADroppedOne() {
        val backlog = VideoBacklog(2)
        assertTrue(backlog.offer(byteArrayOf(1), true))
        assertTrue(backlog.offer(byteArrayOf(2), false))
        assertFalse(backlog.offer(byteArrayOf(3), false))
        assertEquals(1, backlog.poll()!![0].toInt())
        assertFalse("depends on dropped frame 3", backlog.offer(byteArrayOf(4), false))
        assertTrue(backlog.offer(byteArrayOf(5), true))
        assertTrue(backlog.offer(byteArrayOf(6), false))
        assertEquals(5, backlog.poll()!![0].toInt())
        assertEquals(6, backlog.poll()!![0].toInt())
    }
}
