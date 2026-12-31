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
import java.net.InetSocketAddress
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
    @Volatile
    private var configuredCapacity = WebSocketHub.SHORT_VIDEO_QUEUE
    private val hub = WebSocketHub(
        callback = object : ClientCallback {
            override fun onClientConnected(remoteAddr: String) { events.add("connected") }
            override fun onClientDisconnected(reason: String) { events.add("disconnected: $reason") }
            override fun onControlMessage(jsonUtf8: ByteArray) { events.add("json ${jsonUtf8.size}") }
            override fun onTouchEvent(touchBytes: ByteArray) { events.add("touch ${touchBytes.size}") }
        },
        videoCapacity = { configuredCapacity },
        onVideoDelivered = { frames -> delivered.addAndGet(frames) },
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
            val frame = ByteArray(size) { it.toByte() }.also { it[0] = 1 }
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

    @Test
    fun authTokenMatchesTheWebClient() = assertEquals(
        "109079626ba0ba8046977db0decd7fdf299a5d35f4e04fe1f7dcbb6c5c671c73",
        WebSocketHub.authToken(" tesm-aps1 "),
    )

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

    @Test
    fun sendVideoSliceCopiesSliceCleanlyAcrossOffsetsAndRecyclesBuffers() {
        val client = Client()
        val ws = connect(client, "TESMAPS1")
        assertEquals("connected", nextEvent())

        val backing = ByteArray(100_000)
        // Verify non-zero offsets and multiple frame sizes (2-byte, 4-byte, and 10-byte WS headers)
        for ((idx, len) in listOf(40, 2_048, 70_000, 1_500).withIndex()) {
            val offset = 16 + idx * 7
            backing[offset] = WireFormat.TYPE_VIDEO.toByte()
            for (i in 1 until len) backing[offset + i] = ((i + idx * 13) and 0xFF).toByte()
            val expected = backing.copyOfRange(offset, offset + len)
            assertTrue(hub.sendVideoSlice(backing, offset, len, isKeyframe = idx == 0))
            // Immediately mutate caller's backing array to prove the hub owns its pooled copy.
            backing.fill(0x5A, offset, offset + len)
            assertArrayEquals(expected, client.received.poll(5, SECONDS))
        }

        // Verify RFC 6455 Ping -> Pong control handling works without blocking.
        ws.sendPing(ByteBuffer.wrap("hi".toByteArray())).get(5, SECONDS)
        assertTrue(hub.sendControl("""{"ok":1}""".toByteArray()))
        assertArrayEquals("""{"ok":1}""".toByteArray(), client.received.poll(5, SECONDS))

        ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, SECONDS)
        assertEquals("disconnected: closed by client", nextEvent())
    }

    @Test
    fun sendVideoSliceRejectsInvalidBoundsWithoutCorruptingConnection() {
        val client = Client()
        val ws = connect(client, "TESMAPS1")
        assertEquals("connected", nextEvent())

        val buf = ByteArray(32) { it.toByte() }
        assertFalse(hub.sendVideoSlice(buf, -1, 10, true))
        assertFalse(hub.sendVideoSlice(buf, 0, -1, true))
        assertFalse(hub.sendVideoSlice(buf, 0, Int.MIN_VALUE, true))
        assertFalse(hub.sendVideoSlice(buf, 33, 0, true))
        assertFalse(hub.sendVideoSlice(buf, 0, 33, true))
        assertFalse(hub.sendVideoSlice(buf, 20, 13, true))
        assertFalse(hub.sendVideoSlice(buf, Int.MAX_VALUE, 1, true))
        assertFalse(hub.sendVideoSlice(buf, 1, Int.MAX_VALUE, true))

        // Valid slice immediately after rejected bounds must still frame and deliver intact.
        buf[4] = WireFormat.TYPE_VIDEO.toByte()
        val expected = buf.copyOfRange(4, 24)
        assertTrue(hub.sendVideoSlice(buf, 4, 20, true))
        assertArrayEquals(expected, client.received.poll(5, SECONDS))

        ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, SECONDS)
        assertEquals("disconnected: closed by client", nextEvent())
    }

    /** A page behind a link that carries nothing until the test reads. */
    private fun connectWithoutReading(): Socket {
        val socket = Socket()
        socket.receiveBufferSize = 4 * 1024
        socket.connect(InetSocketAddress("127.0.0.1", server.port))
        socket.getOutputStream().write(
            (
                "GET /ws?auth=${WebSocketHub.authToken("TESMAPS1")} HTTP/1.1\r\nUpgrade: websocket\r\n" +
                    "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: abc\r\n\r\n"
                ).toByteArray(),
        )
        assertEquals("connected", nextEvent())
        return socket
    }

    private fun waitForDelivered(count: Int) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (delivered.get() < count && System.nanoTime() < deadline) Thread.sleep(5)
        Thread.sleep(50) // Allow any unexpected extra callback to surface.
        assertEquals(count, delivered.get())
    }

    @Test
    fun reportsEachAcceptedFrameAndSliceOnceAfterLeavingPhone() {
        val client = Client()
        val ws = connect(client, "TESMAPS1")
        assertEquals("connected", nextEvent())

        // Mix sendVideo and sendVideoSlice; every accepted frame must report delivery exactly once.
        val sliceBuf = ByteArray(1024) { it.toByte() }.also { it[16] = WireFormat.TYPE_VIDEO.toByte() }
        repeat(5) { idx ->
            assertTrue(hub.sendVideoSlice(sliceBuf, 16, 512, isKeyframe = idx == 0))
            assertEquals(512, client.received.poll(5, SECONDS)?.size)
        }
        repeat(3) {
            val frame = ByteArray(300) { it.toByte() }.also { it[0] = WireFormat.TYPE_VIDEO.toByte() }
            assertTrue(hub.sendVideo(frame, isKeyframe = false))
            assertEquals(300, client.received.poll(5, SECONDS)?.size)
        }
        waitForDelivered(8)

        ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, SECONDS)
        assertEquals("disconnected: closed by client", nextEvent())
    }

    @Test
    fun reportsFramesThatAKeyframeEvictsOnStalledLink() {
        configuredCapacity = WebSocketHub.SHORT_VIDEO_QUEUE
        connectWithoutReading().use { page ->
            // Fill the socket buffer + queue until a delta is refused.
            val frame = ByteArray(32_000) { it.toByte() }.also { it[0] = WireFormat.TYPE_VIDEO.toByte() }
            var accepted = 0
            while (accepted < 200 && hub.sendVideoSlice(frame, 0, frame.size, isKeyframe = accepted == 0)) {
                accepted++
            }
            assertTrue("Expected queue to saturate on stalled socket, accepted=$accepted", accepted in 2..199)
            Thread.sleep(100)
            val before = delivered.get()
            assertTrue("Expected stalled frames still queued (before=$before accepted=$accepted)", before < accepted)

            // Sending a keyframe evicts the queued deltas and immediately reports them as delivered/evicted.
            assertTrue(hub.sendVideoSlice(frame, 0, frame.size, isKeyframe = true))
            val afterEvict = delivered.get()
            assertTrue("Expected eviction delivery callbacks (before=$before after=$afterEvict accepted=$accepted)", afterEvict > before)

            // Drain HTTP upgrade response headers (\r\n\r\n) and queued video frames cleanly.
            page.soTimeout = 5_000
            val input = DataInputStream(page.getInputStream().buffered())
            var headerTail = 0
            while (headerTail != 0x0D0A0D0A) {
                val b = input.read()
                if (b < 0) break
                headerTail = (headerTail shl 8) or (b and 0xFF)
            }
            val drainBuf = ByteArray(32_000)
            val deadline = System.nanoTime() + 5_000_000_000L
            while (delivered.get() < accepted + 1 && System.nanoTime() < deadline) {
                val avail = input.available()
                if (avail > 0) input.read(drainBuf, 0, minOf(avail, drainBuf.size)) else Thread.sleep(5)
            }
            waitForDelivered(accepted + 1)
        }
    }

    @Test
    fun videoCapacityRespectsLongQueueSettingPerConnection() {
        configuredCapacity = WebSocketHub.LONG_VIDEO_QUEUE
        connectWithoutReading().use {
            val frame = ByteArray(32_000) { it.toByte() }.also { it[0] = WireFormat.TYPE_VIDEO.toByte() }
            var accepted = 0
            while (accepted < 400 && hub.sendVideoSlice(frame, 0, frame.size, isKeyframe = accepted == 0)) {
                accepted++
            }
            assertTrue("Expected > ${WebSocketHub.SHORT_VIDEO_QUEUE} accepted with LONG_VIDEO_QUEUE, got $accepted", accepted >= WebSocketHub.LONG_VIDEO_QUEUE)
        }
    }

    @Test
    fun clientReplacementNeverLeaksFramesOrDoubleFiresOnVideoDelivered() {
        val localEvents = LinkedBlockingQueue<String>()
        val inReplaceWindow = java.util.concurrent.CountDownLatch(1)
        val allowReplaceFinish = java.util.concurrent.CountDownLatch(1)
        val replaceAttempted = AtomicInteger(0)
        val replaceAccepted = AtomicInteger(0)
        val postConnectDelivered = AtomicInteger(0)
        val connectedEpoch = AtomicInteger(0)
        lateinit var testHub: WebSocketHub

        testHub = WebSocketHub(
            callback = object : ClientCallback {
                override fun onClientConnected(remoteAddr: String) {
                    val epoch = connectedEpoch.incrementAndGet()
                    localEvents.add("connected-$epoch")
                }

                override fun onClientDisconnected(reason: String) {
                    localEvents.add("disconnected: $reason")
                    if (reason == "replaced by new client") {
                        // Hold inside disconnect callback while a sender thread tries to enqueue frames.
                        inReplaceWindow.countDown()
                        allowReplaceFinish.await(5, SECONDS)
                    }
                }

                override fun onControlMessage(jsonUtf8: ByteArray) = Unit
                override fun onTouchEvent(touchBytes: ByteArray) = Unit
            },
            onVideoDelivered = { frames ->
                if (connectedEpoch.get() >= 2) {
                    postConnectDelivered.addAndGet(frames)
                }
            },
        ) { WebSocketHub.authToken("TESMAPS1") }

        val localServer = LocalWebServer(webSockets = testHub) { null }
        localServer.serve(ServerSocket(0, 50, InetAddress.getLoopbackAddress()))
        try {
            // 1. Connect client 1 behind a stalled socket and enqueue frames into its backlog.
            val stalled = Socket().apply {
                receiveBufferSize = 4 * 1024
                connect(InetSocketAddress("127.0.0.1", localServer.port))
                getOutputStream().write(
                    (
                        "GET /ws?auth=${WebSocketHub.authToken("TESMAPS1")} HTTP/1.1\r\nUpgrade: websocket\r\n" +
                            "Sec-WebSocket-Version: 13\r\nSec-WebSocket-Key: abc\r\n\r\n"
                        ).toByteArray(),
                )
            }
            assertEquals("connected-1", localEvents.poll(5, SECONDS))
            val staleFrame = ByteArray(32_000) { 0x11 }.also { it[0] = WireFormat.TYPE_VIDEO.toByte() }
            repeat(20) { testHub.sendVideoSlice(staleFrame, 0, staleFrame.size, isKeyframe = it == 0) }

            // 2. Start connecting client 2 (which replaces client 1) in the background.
            val second = Client()
            val secondFuture = HttpClient.newHttpClient().newWebSocketBuilder()
                .buildAsync(URI("ws://127.0.0.1:${localServer.port}/ws?auth=${WebSocketHub.authToken("TESMAPS1")}"), second)

            // Wait until serve() is inside onClientDisconnected("replaced by new client").
            assertTrue(inReplaceWindow.await(5, SECONDS))

            // 3. Hammer sendVideoSlice during the replacement window: active MUST be null so ZERO frames leak!
            val leakedCandidate = ByteArray(64) { 0x22 }.also { it[0] = WireFormat.TYPE_VIDEO.toByte() }
            repeat(50) {
                replaceAttempted.incrementAndGet()
                if (testHub.sendVideoSlice(leakedCandidate, 0, leakedCandidate.size, isKeyframe = false)) {
                    replaceAccepted.incrementAndGet()
                }
            }
            assertEquals(50, replaceAttempted.get())
            assertEquals("No frames may be accepted during client replacement", 0, replaceAccepted.get())

            // Allow replacement to complete and simultaneously drain stalled client 1 so its writeLoop unblocks.
            allowReplaceFinish.countDown()
            val ws2 = secondFuture.get(5, SECONDS)
            assertEquals("disconnected: replaced by new client", localEvents.poll(5, SECONDS))
            assertEquals("connected-2", localEvents.poll(5, SECONDS))

            // Drain client 1's socket; its writeLoop must NOT emit any onVideoDelivered into client 2's epoch!
            runCatching {
                stalled.soTimeout = 500
                val buf = ByteArray(32_768)
                val input = stalled.getInputStream()
                while (input.read(buf) > 0) Unit
            }
            stalled.close()
            Thread.sleep(100)
            assertEquals("Old client must not fire onVideoDelivered after replacement", 0, postConnectDelivered.get())
            assertNull("New client must not receive pre-connect or stale frames", second.received.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS))

            // 4. Send 4 post-connect frames to client 2 and verify exact 1:1 receipt and delivery count.
            repeat(4) { idx ->
                val fresh = ByteArray(128) { (0x40 + idx).toByte() }.also { it[0] = WireFormat.TYPE_VIDEO.toByte() }
                assertTrue(testHub.sendVideoSlice(fresh, 0, fresh.size, isKeyframe = idx == 0))
                assertArrayEquals(fresh, second.received.poll(5, SECONDS))
            }
            val deadline = System.nanoTime() + 5_000_000_000L
            while (postConnectDelivered.get() < 4 && System.nanoTime() < deadline) Thread.sleep(5)
            Thread.sleep(50)
            assertEquals(4, postConnectDelivered.get())

            ws2.sendClose(WebSocket.NORMAL_CLOSURE, "").get(5, SECONDS)
            assertEquals("disconnected: closed by client", localEvents.poll(5, SECONDS))
        } finally {
            localServer.stop()
        }
    }
}
