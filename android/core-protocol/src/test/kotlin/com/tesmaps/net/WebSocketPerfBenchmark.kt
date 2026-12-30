package com.tesmaps.net

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Frozen shared benchmark for WebSocket TCP fallback throughput, control RTT under video load, and allocs.
 * Run with `-Dtesmaps.bench=true`.
 */
class WebSocketPerfBenchmark {

    private fun threadAllocBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean()
        return if (bean is com.sun.management.ThreadMXBean && bean.isThreadAllocatedMemorySupported) {
            bean.getCurrentThreadAllocatedBytes()
        } else -1L
    }

    @Test
    fun benchmarkWebSocketVideoAndPingRtt() {
        assumeTrue(System.getenv("TESMAPS_BENCH") == "1" || System.getProperty("tesmaps.bench") == "true")
        val connected = CountDownLatch(1)
        lateinit var hub: WebSocketHub
        val touchCount = AtomicInteger(0)
        hub = WebSocketHub(
            object : ClientCallback {
                override fun onClientConnected(remoteAddr: String) { connected.countDown() }
                override fun onClientDisconnected(reason: String) = Unit
                override fun onControlMessage(jsonUtf8: ByteArray) {
                    val msg = WireFormat.decodeControlMessage(jsonUtf8)
                    if (msg is WireFormat.ControlMessage.Ping) {
                        hub.sendControl(
                            WireFormat.encodeControlMessage(
                                WireFormat.ControlMessage.Pong(msg.ts, System.currentTimeMillis(), msg.seq),
                            ),
                        )
                    }
                }
                override fun onTouchEvent(touchBytes: ByteArray) { touchCount.incrementAndGet() }
            },
        ) { WebSocketHub.authToken("TESMAPS1") }

        val server = LocalWebServer(webSockets = hub) { null }
        server.serve(ServerSocket(0, 50, InetAddress.getLoopbackAddress()))

        val warmup = 100
        val measured = 600
        val frameSize = 60_000
        val videoRx = AtomicInteger(0)
        val inFlight = AtomicInteger(0)
        val pongTimes = LongArray(60)
        val pongRecv = AtomicInteger(0)
        val sentPingNs = java.util.concurrent.ConcurrentHashMap<Long, Long>()
        val allVideoDone = CountDownLatch(1)
        val allPongsDone = CountDownLatch(pongTimes.size)

        val client = object : WebSocket.Listener {
            private var acc = java.io.ByteArrayOutputStream(frameSize + 64)
            override fun onBinary(ws: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
                val arr = ByteArray(data.remaining()).also(data::get)
                acc.write(arr)
                if (last) {
                    val msg = acc.toByteArray()
                    acc.reset()
                    if (msg.isNotEmpty() && msg[0].toInt() == WireFormat.TYPE_VIDEO) {
                        inFlight.decrementAndGet()
                        if (videoRx.incrementAndGet() == warmup + measured) allVideoDone.countDown()
                    } else if (msg.isNotEmpty() && msg[0] == '{'.code.toByte()) {
                        val ctrl = WireFormat.decodeControlMessage(msg)
                        if (ctrl is WireFormat.ControlMessage.Pong && ctrl.seq != null) {
                            val sent = sentPingNs.remove(ctrl.seq)
                            if (sent != null) {
                                val idx = pongRecv.getAndIncrement()
                                if (idx < pongTimes.size) {
                                    pongTimes[idx] = System.nanoTime() - sent
                                    allPongsDone.countDown()
                                }
                            }
                        }
                    }
                }
                ws.request(1)
                return null
            }
        }

        val ws = HttpClient.newHttpClient().newWebSocketBuilder()
            .buildAsync(URI("ws://127.0.0.1:${server.port}/ws?auth=${WebSocketHub.authToken("TESMAPS1")}"), client)
            .get(5, TimeUnit.SECONDS)
        check(connected.await(5, TimeUnit.SECONDS))

        val templateFrame = ByteArray(frameSize) { (it and 0xFF).toByte() }.also {
            WireFormat.writeVideoHeader(it, 0, WireFormat.FLAG_VIDEO_KEYFRAME, 1, 1000L, 1920, 1080)
        }

        // Warmup (bounded in-flight <= 32 so zero drops)
        repeat(warmup) { i ->
            while (inFlight.get() >= 32) Thread.yield()
            check(hub.sendVideoSlice(templateFrame, 0, templateFrame.size, i % 60 == 0))
            inFlight.incrementAndGet()
        }
        while (videoRx.get() < warmup) Thread.sleep(1)

        // Interleaved ping + touch sender
        val pingThread = Thread {
            val touchPayload = WireFormat.encodeTouchEvent(
                WireFormat.TouchEvent(WireFormat.TOUCH_ACTION_MOVE, 0, listOf(WireFormat.TouchPointer(0, 1000, 2000))),
            )
            for (seq in 1L..pongTimes.size.toLong()) {
                val ping = WireFormat.encodeControlMessage(WireFormat.ControlMessage.Ping(System.currentTimeMillis(), seq))
                sentPingNs[seq] = System.nanoTime()
                ws.sendBinary(ByteBuffer.wrap(ping), true).join()
                ws.sendBinary(ByteBuffer.wrap(touchPayload), true).join()
                Thread.sleep(2)
            }
        }.apply { isDaemon = true; start() }

        val allocBefore = threadAllocBytes()
        val t0 = System.nanoTime()
        repeat(measured) { i ->
            while (inFlight.get() >= 32) Thread.yield()
            check(hub.sendVideoSlice(templateFrame, 0, templateFrame.size, i % 60 == 0))
            inFlight.incrementAndGet()
        }
        check(allVideoDone.await(20, TimeUnit.SECONDS))
        val elapsedNs = (System.nanoTime() - t0).coerceAtLeast(1L)
        val allocAfter = threadAllocBytes()
        check(allPongsDone.await(10, TimeUnit.SECONDS))
        pingThread.join(2000)

        ws.sendClose(WebSocket.NORMAL_CLOSURE, "").get(2, TimeUnit.SECONDS)
        server.stop()

        pongTimes.sort()
        val p50Ms = pongTimes[pongTimes.size / 2] / 1_000_000.0
        val p95Ms = pongTimes[(pongTimes.size * 95) / 100] / 1_000_000.0
        val mbps = (measured.toDouble() * frameSize * 8.0) / (elapsedNs / 1e3)
        val allocPerFrame = if (allocBefore >= 0) (allocAfter - allocBefore).toDouble() / measured else -1.0

        println(
            """BENCH_JSON:{"suite":"ws_video_and_ping","frames":$measured,"throughput_mbps":${"%.1f".format(mbps)},"us_per_frame":${"%.1f".format(elapsedNs / 1000.0 / measured)},"ping_rtt_p50_ms":${"%.3f".format(p50Ms)},"ping_rtt_p95_ms":${"%.3f".format(p95Ms)},"caller_alloc_bytes_per_frame":${"%.1f".format(allocPerFrame)},"touches_received":${touchCount.get()}}"""
        )
    }
}
