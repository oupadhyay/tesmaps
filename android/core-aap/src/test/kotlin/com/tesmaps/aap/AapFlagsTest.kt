package com.tesmaps.aap

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.TrustManagerFactory

/**
 * Tests for every behavioral flag in [AapSessionOptions] (`preferAes128`, `videoWindow`, `readHook`, `flowControl`)
 * and dynamic ACK pacing (`setMaxFps`), proving exact 0.4.1 parity when all flags are OFF and full functionality
 * when each flag is ON.
 */
class AapFlagsTest {

    private class PeerHarness(
        val session: AapSession,
        val server: ServerSocket,
        val phone: Socket,
        val serverEngine: SSLEngine,
        val link: AapConnection,
        val ended: CountDownLatch,
        val endReason: AtomicReference<String?>,
        val frames: LinkedBlockingQueue<Long>,
    ) : AutoCloseable {
        fun setupVideo(expectedWindow: Int): Int {
            link.send(AapChannel.VIDEO, AapId.CHANNEL_OPEN_REQUEST, proto { int(1, 0).int(2, AapChannel.VIDEO) }, control = true)
            assertEquals(AapId.CHANNEL_OPEN_RESPONSE, link.receive().id)
            link.send(AapChannel.VIDEO, AapId.MEDIA_SETUP, proto { int(1, 3) })
            val cfgMsg = link.receive()
            assertEquals(AapId.MEDIA_CONFIG, cfgMsg.id)
            val cfg = ProtoMessage.parse(cfgMsg.body)
            assertEquals(2, cfg.int(1))
            val window = cfg.int(2)!!
            assertEquals(expectedWindow, window)
            assertEquals(AapId.VIDEO_FOCUS_NOTIFICATION, link.receive().id)
            return window
        }

        fun startStream(sessionId: Int) {
            link.send(AapChannel.VIDEO, AapId.MEDIA_START, proto { int(1, sessionId).int(2, 0) })
            link.send(AapChannel.VIDEO, AapId.MEDIA_CODEC_CONFIG, CODEC_CONFIG)
        }

        fun sendPFrame(timestampUs: Long) {
            val body = tsPrefix(timestampUs) + byteArrayOf(0, 0, 0, 1, 0x41, 0x11, 0x22, 0x33)
            link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, body)
        }

        fun sendKeyframe(timestampUs: Long) {
            val body = tsPrefix(timestampUs) + byteArrayOf(0, 0, 0, 1, 0x65, 0x44, 0x55, 0x66)
            link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, body)
        }

        fun expectVideoAck(expectedSession: Int, expectedCount: Int = 1): ProtoMessage {
            val m = link.receive()
            assertEquals(AapChannel.VIDEO, m.channel)
            assertEquals(AapId.MEDIA_ACK, m.id)
            val parsed = ProtoMessage.parse(m.body)
            assertEquals(expectedSession, parsed.int(1))
            assertEquals(expectedCount, parsed.int(2))
            return parsed
        }

        fun assertNoVideoAckFor(waitMs: Int) {
            val prevTimeout = phone.soTimeout
            phone.soTimeout = waitMs
            try {
                val unexpected = link.receive()
                throw AssertionError("Expected no message for ${waitMs}ms, got ch=${unexpected.channel} id=${unexpected.id}")
            } catch (_: SocketTimeoutException) {
                // Expected: ACK is held.
            } finally {
                phone.soTimeout = prevTimeout
            }
        }

        fun stopCleanly() {
            session.stop()
            val bye = link.receive()
            assertEquals(AapId.BYEBYE_REQUEST, bye.id)
            link.send(0, AapId.BYEBYE_RESPONSE, ByteArray(0))
            assertTrue("session ended cleanly", ended.await(5, TimeUnit.SECONDS))
        }

        override fun close() {
            session.stop()
            runCatching { phone.close() }
            runCatching { server.close() }
        }
    }

    private fun startHarness(
        options: AapSessionOptions = AapSessionOptions(),
        video: AapVideoConfig = AapVideoConfig(AapResolution.P720, fps = 60),
        serverRespectsClientCipherOrder: Boolean = false,
        onFrameCallback: ((AapSession, Long, Boolean) -> Unit)? = null,
    ): PeerHarness {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        server.soTimeout = 10_000
        val ended = CountDownLatch(1)
        val endReason = AtomicReference<String?>()
        val frames = LinkedBlockingQueue<Long>()
        lateinit var session: AapSession
        val listener = object : AapSession.Listener {
            override fun onStatus(message: String) = Unit
            override fun onVideo(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) = Unit
            override fun onVideoBuffer(
                buffer: ByteArray,
                payloadOffset: Int,
                payloadLength: Int,
                timestampUs: Long,
                isKeyframe: Boolean,
            ) {
                frames.add(timestampUs)
                onFrameCallback?.invoke(session, timestampUs, isKeyframe)
            }

            override fun onEnded(reason: String, byUser: Boolean) {
                endReason.set(reason)
                ended.countDown()
            }
        }
        val freshId = if (serverRespectsClientCipherOrder) HeadUnitIdentity.load(folder.root)!! else identity
        session = AapSession(freshId, video, listener, port = server.localPort, options = options)
        session.start()

        val phone = server.accept().apply {
            tcpNoDelay = true
            soTimeout = 10_000
        }
        val serverEngine = phoneTls.createSSLEngine().apply {
            useClientMode = false
            needClientAuth = true
            if (serverRespectsClientCipherOrder) {
                sslParameters = sslParameters.apply { useCipherSuitesOrder = false }
            }
        }
        val link = AapConnection(serverEngine, phone.getInputStream(), phone.getOutputStream())
        assertEquals(AapId.VERSION_REQUEST, link.receive().id)
        link.sendPlain(AapId.VERSION_RESPONSE, byteArrayOf(0, 1, 0, 7, 0, 0))
        link.handshake()
        assertEquals(AapId.AUTH_COMPLETE, link.receive().id)
        return PeerHarness(session, server, phone, serverEngine, link, ended, endReason, frames)
    }

    @Test
    fun defaultOptionsMatch041Parity() {
        // Arrange: default AapSessionOptions() has all behavioral flags OFF.
        val opts = AapSessionOptions()
        assertFalse(opts.flowControl)
        assertEquals(8, opts.videoWindow)
        assertFalse(opts.preferAes128)
        assertNull(opts.readHook)

        // Default engine() must preserve JVM default cipher order (unmodified).
        val defaultEngineSuites = identity.engine().enabledCipherSuites
        val explicitOffSuites = identity.engine(preferAes128 = false).enabledCipherSuites
        assertArrayEquals(defaultEngineSuites, explicitOffSuites)

        // Real session with default options advertises window=8 and ACKs every frame immediately without onVideoDelivered.
        startHarness(options = opts).use { h ->
            h.setupVideo(expectedWindow = 8)
            h.startStream(sessionId = 1)
            h.expectVideoAck(expectedSession = 1) // MEDIA_CODEC_CONFIG

            // Send 16 frames (> window) without calling onVideoDelivered: every frame must ACK immediately.
            for (i in 1L..16L) {
                h.sendPFrame(i * 16_666L)
                h.expectVideoAck(expectedSession = 1)
                assertEquals(i * 16_666L, h.frames.poll(5, TimeUnit.SECONDS))
            }
            h.stopCleanly()
        }
    }

    @Test
    fun preferAes128FlagControlsCipherSuiteOrderingAndHandshakeNegotiation() {
        val defaultCiphers = identity.engine(preferAes128 = false).enabledCipherSuites
        val preferredCiphers = identity.engine(preferAes128 = true).enabledCipherSuites
        assertEquals(defaultCiphers.toSet(), preferredCiphers.toSet())
        assertEquals("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", preferredCiphers[0])

        // Compare against a clean JVM default SSLContext engine to confirm preferAes128=false does not reorder.
        val rawDefault = phoneTls.createSSLEngine("android-auto", 5277).apply {
            useClientMode = true
            enabledProtocols = arrayOf("TLSv1.2")
        }.enabledCipherSuites
        assertArrayEquals("preferAes128=false must match JVM default suite order", rawDefault, defaultCiphers)

        // End-to-end session with preferAes128=true negotiates AES_128_GCM when server respects client order.
        startHarness(
            options = AapSessionOptions(preferAes128 = true),
            serverRespectsClientCipherOrder = true,
        ).use { h ->
            assertTrue(
                "Expected AES_128_GCM suite, got ${h.serverEngine.session.cipherSuite}",
                h.serverEngine.session.cipherSuite.contains("AES_128_GCM"),
            )
            h.setupVideo(expectedWindow = 8)
            h.stopCleanly()
        }
    }

    @Test
    fun videoWindowOptionControlsMediaConfigAndClampsOutOfRangeValues() {
        for ((requested, expected) in listOf(8 to 8, 16 to 16, 0 to 1, -5 to 1, 64 to 32)) {
            startHarness(options = AapSessionOptions(videoWindow = requested)).use { h ->
                assertEquals(expected, h.setupVideo(expectedWindow = expected))
                h.stopCleanly()
            }
        }
    }

    @Test
    fun connectionAfterReadHookInvokedOnlyForPositiveByteReads() {
        // Synthetic frame: ch=0, flags=FIRST|LAST (0x03), len=3, id=PING_REQUEST (0x000B), body=0x77.
        val chunks = listOf(
            ByteArray(0), // 0-byte read: must NOT invoke afterRead
            byteArrayOf(0, 0x03, 0, 3),
            ByteArray(0), // 0-byte read: must NOT invoke afterRead
            byteArrayOf(0x00, 0x0B, 0x77),
        )
        var chunkIdx = 0
        val input = object : InputStream() {
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (chunkIdx >= chunks.size) return -1
                val src = chunks[chunkIdx++]
                if (src.isEmpty()) return 0
                src.copyInto(b, off)
                return src.size
            }
        }
        val readCalls = AtomicInteger(0)
        val conn = AapConnection(identity.engine(), input, ByteArrayOutputStream()) {
            readCalls.incrementAndGet()
        }
        val msg = conn.receive()
        assertEquals(AapId.PING_REQUEST, msg.id)
        assertArrayEquals(byteArrayOf(0x77), msg.body)
        assertEquals("afterRead must fire once per read > 0 bytes", 2, readCalls.get())
    }

    @Test
    fun readHookInvokedOnEverySocketReadAndClosedExactlyOnceOnStop() {
        val afterReads = AtomicInteger(0)
        val closeCount = AtomicInteger(0)
        val hookedSocket = AtomicReference<Socket?>()
        val options = AapSessionOptions(
            readHook = { sock ->
                hookedSocket.set(sock)
                object : AapSession.ReadHook {
                    override fun afterRead() {
                        afterReads.incrementAndGet()
                    }

                    override fun close() {
                        closeCount.incrementAndGet()
                    }
                }
            },
        )
        startHarness(options = options).use { h ->
            assertNotNull("readHook received connected socket", hookedSocket.get())
            h.setupVideo(expectedWindow = 8)
            h.startStream(sessionId = 1)
            h.expectVideoAck(1)
            repeat(30) { i ->
                h.sendPFrame(i.toLong() * 16_000L)
                h.expectVideoAck(1)
            }
            assertTrue("expected >= 30 afterRead calls, got ${afterReads.get()}", afterReads.get() >= 30)
            assertEquals("hook must stay open while session runs", 0, closeCount.get())

            h.stopCleanly()
            assertEquals("hook must be closed exactly once", 1, closeCount.get())
            assertTrue("socket must be closed", hookedSocket.get()!!.isClosed)
        }
    }

    @Test
    fun readHookClosedCleanlyOnAbruptPeerDisconnect() {
        val closeCount = AtomicInteger(0)
        val options = AapSessionOptions(
            readHook = {
                object : AapSession.ReadHook {
                    override fun afterRead() = Unit
                    override fun close() {
                        closeCount.incrementAndGet()
                    }
                }
            },
        )
        startHarness(options = options).use { h ->
            h.phone.close()
            assertTrue("session ended after EOF", h.ended.await(5, TimeUnit.SECONDS))
            assertEquals("hook closed exactly once on EOF", 1, closeCount.get())
        }
    }

    @Test
    fun flowControlHoldsFramesUntilDeliveredAndHandlesMultiFrameBursts() {
        startHarness(options = AapSessionOptions(flowControl = true, videoWindow = 8)).use { h ->
            h.setupVideo(expectedWindow = 8)
            h.startStream(sessionId = 11)
            // MEDIA_CODEC_CONFIG must ACK immediately even with flowControl=true.
            h.expectVideoAck(expectedSession = 11)

            // Send 5 frames without delivery confirmations -> zero ACKs emitted.
            for (i in 1L..5L) {
                h.sendPFrame(i * 16_666L)
                assertEquals(i * 16_666L, h.frames.poll(5, TimeUnit.SECONDS))
            }
            h.assertNoVideoAckFor(150)

            // Report 3 delivered from another thread -> exactly 3 ACKs released.
            val reportThread = Thread { h.session.onVideoDelivered(3) }.apply { start() }
            reportThread.join(2_000)
            repeat(3) { h.expectVideoAck(expectedSession = 11, expectedCount = 1) }
            h.assertNoVideoAckFor(150)

            // Report 10 delivered (excess over 2 remaining) -> only 2 ACKs released, excess does not pre-credit.
            h.session.onVideoDelivered(10)
            repeat(2) { h.expectVideoAck(expectedSession = 11, expectedCount = 1) }
            h.assertNoVideoAckFor(150)

            // Next frame must still be held until its own delivery confirmation arrives.
            h.sendPFrame(6 * 16_666L)
            assertEquals(6 * 16_666L, h.frames.poll(5, TimeUnit.SECONDS))
            h.assertNoVideoAckFor(150)
            h.session.onVideoDelivered(1)
            h.expectVideoAck(expectedSession = 11, expectedCount = 1)

            h.stopCleanly()
        }
    }

    @Test
    fun flowControlHandlesSynchronousOnVideoDeliveredInsideListener() {
        startHarness(
            options = AapSessionOptions(flowControl = true, videoWindow = 8),
            onFrameCallback = { session, _, _ -> session.onVideoDelivered(1) },
        ).use { h ->
            h.setupVideo(expectedWindow = 8)
            h.startStream(sessionId = 5)
            h.expectVideoAck(expectedSession = 5)

            for (i in 1L..20L) {
                h.sendPFrame(i * 16_666L)
                h.expectVideoAck(expectedSession = 5)
                assertEquals(i * 16_666L, h.frames.poll(5, TimeUnit.SECONDS))
            }
            h.stopCleanly()
        }
    }

    @Test
    fun flowControlOverdueReleasePreventsPermanentHangAndReleaseVideoFlushesRemaining() {
        startHarness(options = AapSessionOptions(flowControl = true, videoWindow = 8)).use { h ->
            h.setupVideo(expectedWindow = 8)
            h.startStream(sessionId = 3)
            h.expectVideoAck(expectedSession = 3)

            // Fill full window (8 frames) with zero delivery reports.
            for (i in 1L..8L) {
                h.sendPFrame(i * 16_666L)
                assertEquals(i * 16_666L, h.frames.poll(5, TimeUnit.SECONDS))
            }

            // Wait for overdue recovery (~2s): exactly 1 overdue ACK must arrive automatically.
            val waitStartMs = System.nanoTime() / 1_000_000
            h.expectVideoAck(expectedSession = 3)
            val elapsedMs = System.nanoTime() / 1_000_000 - waitStartMs
            assertTrue("overdue ACK should fire around 2000ms (got ${elapsedMs}ms)", elapsedMs in 1_500L..4_000L)

            // Client departs: releaseVideo() flushes the remaining 7 held ACKs immediately.
            h.session.releaseVideo()
            repeat(7) { h.expectVideoAck(expectedSession = 3) }
            h.assertNoVideoAckFor(150)

            h.stopCleanly()
        }
    }

    @Test
    fun flowControlSessionSwitchAndMediaStopPreserveStrictOldSessionAckOrder() {
        startHarness(options = AapSessionOptions(flowControl = true, videoWindow = 8)).use { h ->
            h.setupVideo(expectedWindow = 8)

            // Session 7: codec config + 4 held frames; deliver 1 before switching.
            h.startStream(sessionId = 7)
            h.expectVideoAck(expectedSession = 7) // codec config
            for (i in 1L..4L) {
                h.sendPFrame(i * 16_666L)
                assertEquals(i * 16_666L, h.frames.poll(5, TimeUnit.SECONDS))
            }
            h.session.onVideoDelivered(1)
            h.expectVideoAck(expectedSession = 7) // 1 delivered frame

            // Switch immediately to session 99 while 3 frames of session 7 remain held.
            h.startStream(sessionId = 99)
            h.sendPFrame(5 * 16_666L)
            assertEquals(5 * 16_666L, h.frames.poll(5, TimeUnit.SECONDS))
            h.session.onVideoDelivered(1)

            // Must see: 3 flushed session-7 ACKs, then session-99 codec config ACK, then session-99 frame ACK.
            val sessions = List(5) {
                val m = h.link.receive()
                assertEquals(AapChannel.VIDEO, m.channel)
                assertEquals(AapId.MEDIA_ACK, m.id)
                ProtoMessage.parse(m.body).int(1)!!
            }
            assertEquals(listOf(7, 7, 7, 99, 99), sessions)

            // Now hold 2 frames in session 99, send MEDIA_STOP -> flushes both under session 99 before session 100.
            h.sendPFrame(6 * 16_666L)
            h.sendPFrame(7 * 16_666L)
            assertEquals(6 * 16_666L, h.frames.poll(5, TimeUnit.SECONDS))
            assertEquals(7 * 16_666L, h.frames.poll(5, TimeUnit.SECONDS))
            h.link.send(AapChannel.VIDEO, AapId.MEDIA_STOP, ByteArray(0))
            h.startStream(sessionId = 100)

            val afterStop = List(3) {
                val m = h.link.receive()
                assertEquals(AapId.MEDIA_ACK, m.id)
                ProtoMessage.parse(m.body).int(1)!!
            }
            assertEquals(listOf(99, 99, 100), afterStop)

            h.stopCleanly()
        }
    }

    @Test
    fun flowControlStopNeverDeadlocksWithHeldAcksAndSilentPeer() {
        startHarness(options = AapSessionOptions(flowControl = true, videoWindow = 8)).use { h ->
            h.setupVideo(expectedWindow = 8)
            h.startStream(sessionId = 2)
            h.expectVideoAck(expectedSession = 2)

            // Fill window with 8 held frames; never deliver and never reply to BYEBYE.
            for (i in 1L..8L) {
                h.sendPFrame(i * 16_666L)
                assertEquals(i * 16_666L, h.frames.poll(5, TimeUnit.SECONDS))
            }

            val stopCallStart = System.nanoTime()
            h.session.stop("held-ack-stop")
            val stopCallMs = (System.nanoTime() - stopCallStart) / 1_000_000
            assertTrue("stop() must not block (took ${stopCallMs}ms)", stopCallMs < 500)
            assertTrue("session must exit cleanly within 3s", h.ended.await(3, TimeUnit.SECONDS))
            assertEquals("held-ack-stop", h.endReason.get())
        }
    }

    @Test
    fun setMaxFpsDynamicallyPacesAcksAndRevertsToFullRate() {
        for (flowControl in listOf(false, true)) {
            startHarness(
                options = AapSessionOptions(flowControl = flowControl, videoWindow = 10),
                video = AapVideoConfig(AapResolution.P720, fps = 60),
                onFrameCallback = { session, _, _ -> if (flowControl) session.onVideoDelivered(1) },
            ).use { h ->
                val window = h.setupVideo(expectedWindow = 10)
                h.startStream(sessionId = 1)
                h.expectVideoAck(expectedSession = 1)

                val permits = AtomicInteger(window)
                val produced = AtomicInteger(0)
                val stopProducer = AtomicBoolean(false)

                // Background ACK reader returning permits to the window-respecting producer.
                val ackReader = Thread {
                    try {
                        while (!stopProducer.get()) {
                            val m = h.link.receive()
                            if (m.channel == AapChannel.VIDEO && m.id == AapId.MEDIA_ACK) {
                                permits.addAndGet(ProtoMessage.parse(m.body).int(2) ?: 1)
                            }
                        }
                    } catch (_: Throwable) {
                    }
                }.apply { isDaemon = true; start() }

                // 60 Hz display-tick producer that respects the advertised window.
                val producer = Thread {
                    val startNs = System.nanoTime()
                    var tick = 0
                    while (!stopProducer.get()) {
                        val nextTick = startNs + (++tick) * 1_000_000_000L / 60
                        while (System.nanoTime() < nextTick && !stopProducer.get()) {
                            LockSupport.parkNanos(nextTick - System.nanoTime())
                        }
                        if (stopProducer.get()) break
                        if (permits.get() > 0) {
                            permits.decrementAndGet()
                            val idx = produced.incrementAndGet()
                            runCatching { h.sendPFrame(idx.toLong() * 16_666L) }
                        }
                    }
                }.apply { isDaemon = true; start() }

                try {
                    // 1. Warm up at full 60 fps.
                    Thread.sleep(300)

                    // 2. Dynamically cap at 30 fps (no stream restart).
                    h.session.setMaxFps(30)
                    Thread.sleep(350) // allow initial window permits to settle
                    val beforeCap = produced.get()
                    val t0 = System.nanoTime()
                    Thread.sleep(1_200)
                    val cappedFps = (produced.get() - beforeCap) / ((System.nanoTime() - t0) / 1e9)
                    assertTrue(
                        "flowControl=$flowControl: expected ~30 fps under setMaxFps(30), got $cappedFps",
                        cappedFps in 26.0..34.0,
                    )

                    // 3. Remove cap via setMaxFps(0) -> flushes held ACKs and returns to ~60 fps.
                    h.session.setMaxFps(0)
                    Thread.sleep(250)
                    val beforeUncap = produced.get()
                    val t1 = System.nanoTime()
                    Thread.sleep(1_000)
                    val uncappedFps = (produced.get() - beforeUncap) / ((System.nanoTime() - t1) / 1e9)
                    assertTrue(
                        "flowControl=$flowControl: expected ~60 fps after setMaxFps(0), got $uncappedFps",
                        uncappedFps in 50.0..66.0,
                    )
                } finally {
                    stopProducer.set(true)
                    h.session.stop()
                    runCatching { h.phone.close() }
                    producer.join(2_000)
                    ackReader.join(2_000)
                }
            }
        }
    }

    @Test
    fun flowControlPausesWindowProducerDuringOutageAndResumesCleanly() {
        val linkUp = AtomicBoolean(true)
        val queue = LinkedBlockingQueue<Long>()
        val refused = AtomicInteger(0)
        val delivered = AtomicInteger(0)
        val carrierStop = AtomicBoolean(false)
        val sessionRef = AtomicReference<AapSession>()

        startHarness(
            options = AapSessionOptions(flowControl = true, videoWindow = 12),
            onFrameCallback = { session, ts, _ ->
                sessionRef.set(session)
                if (queue.size >= 60) {
                    refused.incrementAndGet()
                    session.onVideoDelivered(1)
                } else {
                    queue.add(ts)
                }
            },
        ).use { h ->
            val window = h.setupVideo(expectedWindow = 12)
            h.startStream(sessionId = 1)
            h.expectVideoAck(expectedSession = 1)

            val permits = AtomicInteger(window)
            val produced = AtomicInteger(0)
            val stopAll = AtomicBoolean(false)

            val carrier = Thread {
                while (!carrierStop.get()) {
                    if (!linkUp.get()) {
                        Thread.sleep(5)
                        continue
                    }
                    val ts = queue.poll(5, TimeUnit.MILLISECONDS) ?: continue
                    delivered.incrementAndGet()
                    sessionRef.get()?.onVideoDelivered(1)
                    // Keep reference used
                    if (ts < 0) break
                }
            }.apply { isDaemon = true; start() }

            val ackReader = Thread {
                try {
                    while (!stopAll.get()) {
                        val m = h.link.receive()
                        if (m.channel == AapChannel.VIDEO && m.id == AapId.MEDIA_ACK) {
                            permits.addAndGet(ProtoMessage.parse(m.body).int(2) ?: 1)
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply { isDaemon = true; start() }

            val producer = Thread {
                val startNs = System.nanoTime()
                var tick = 0
                while (!stopAll.get()) {
                    val nextTick = startNs + (++tick) * 1_000_000_000L / 60
                    while (System.nanoTime() < nextTick && !stopAll.get()) {
                        LockSupport.parkNanos(nextTick - System.nanoTime())
                    }
                    if (stopAll.get()) break
                    if (permits.get() > 0) {
                        permits.decrementAndGet()
                        val idx = produced.incrementAndGet()
                        runCatching { h.sendPFrame(idx.toLong() * 16_666L) }
                    }
                }
            }.apply { isDaemon = true; start() }

            try {
                // Warmup
                Thread.sleep(400)
                assertTrue("should deliver frames before outage", delivered.get() > 15)

                // Simulate 1.2s link outage: producer must pause at <= window frames!
                linkUp.set(false)
                val beforeOutage = produced.get()
                Thread.sleep(1_200)
                val madeDuringOutage = produced.get() - beforeOutage
                assertEquals("zero frames refused during outage", 0, refused.get())
                assertTrue(
                    "producer must pause at window ($window), made $madeDuringOutage frames during 1.2s outage",
                    madeDuringOutage <= window + 2,
                )

                // Restore link: producer must smoothly resume full rate.
                linkUp.set(true)
                Thread.sleep(250)
                val beforeResume = produced.get()
                val tResume = System.nanoTime()
                Thread.sleep(800)
                val resumeFps = (produced.get() - beforeResume) / ((System.nanoTime() - tResume) / 1e9)
                assertEquals("zero frames refused after recovery", 0, refused.get())
                assertTrue("expected full rate after recovery, got $resumeFps fps", resumeFps >= 48.0)
            } finally {
                stopAll.set(true)
                carrierStop.set(true)
                h.session.stop()
                runCatching { h.phone.close() }
                producer.join(2_000)
                ackReader.join(2_000)
                carrier.join(2_000)
            }
        }
    }

    companion object {
        private val CODEC_CONFIG = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x2A, 0, 0, 0, 1, 0x68, 0xCE.toByte())
        private fun tsPrefix(ts: Long): ByteArray = ByteArray(8) { (ts ushr (56 - 8 * it)).toByte() }

        @ClassRule
        @JvmField
        val folder = TemporaryFolder()
        private lateinit var identity: HeadUnitIdentity
        private lateinit var phoneTls: SSLContext

        @BeforeClass
        @JvmStatic
        fun makeCertificates() {
            val store = File(folder.root, "flags.p12")
            val password = "throwaway"
            val keytool = File(System.getProperty("java.home"), "bin/keytool").path
            val proc = ProcessBuilder(
                keytool, "-genkeypair", "-alias", "t", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=flags",
                "-storetype", "PKCS12", "-keystore", store.path, "-storepass", password,
            ).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            check(proc.waitFor() == 0) { out }

            val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, password.toCharArray()) } }
            fun pem(label: String, der: ByteArray) =
                "-----BEGIN $label-----\n${Base64.getMimeEncoder().encodeToString(der)}\n-----END $label-----\n"
            File(folder.root, HeadUnitIdentity.CERT_FILE).writeText(pem("CERTIFICATE", keys.getCertificate("t").encoded))
            File(folder.root, HeadUnitIdentity.KEY_FILE)
                .writeText(pem("PRIVATE KEY", keys.getKey("t", password.toCharArray()).encoded))
            identity = HeadUnitIdentity.load(folder.root)!!

            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
                init(keys, password.toCharArray())
            }
            val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("t", keys.getCertificate("t")) })
            }
            phoneTls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, trust.trustManagers, null) }
        }
    }
}
