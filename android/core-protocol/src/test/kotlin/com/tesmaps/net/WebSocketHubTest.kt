package com.tesmaps.net

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.SECONDS

class WebSocketHubTest {

    private val events = LinkedBlockingQueue<String>()
    private val hub = WebSocketHub(
        object : ClientCallback {
            override fun onClientConnected(remoteAddr: String) { events.add("connected") }
            override fun onClientDisconnected(reason: String) { events.add("disconnected: $reason") }
            override fun onControlMessage(jsonUtf8: ByteArray) { events.add("json ${jsonUtf8.size}") }
            override fun onTouchEvent(touchBytes: ByteArray) { events.add("touch ${touchBytes.size}") }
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
}
