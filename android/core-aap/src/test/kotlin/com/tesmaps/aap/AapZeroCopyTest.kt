package com.tesmaps.aap

import com.tesmaps.net.WireFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** Unit tests covering zero-copy AAP framing, headroom invariants, cipher preference, and fast protobuf encoding. */
class AapZeroCopyTest {

    @Test
    fun preferHardwareCiphersPrioritizesAes128GcmAndPreservesFallbacks() {
        val available = arrayOf(
            "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA",
            "TLS_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
            "TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA",
        )
        val ordered = HeadUnitIdentity.preferHardwareCiphers(available)
        assertEquals(available.size, ordered.size)
        assertEquals(available.toSet(), ordered.toSet())
        assertEquals("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", ordered[0])
        assertEquals("TLS_RSA_WITH_AES_128_GCM_SHA256", ordered[1])
        assertEquals("TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384", ordered[2])
        assertEquals("TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA", ordered[3])
        assertEquals("TLS_ECDHE_ECDSA_WITH_AES_256_CBC_SHA", ordered[4])
    }

    @Test
    fun handshakeNegotiatesAes128GcmCipherSuite() {
        val pair = createConnectedPair(serverRespectsClientOrder = true, preferAes128 = true)
        try {
            assertEquals("TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", pair.clientEngine.enabledCipherSuites[0])
            assertTrue(
                "Expected AES_128_GCM cipher when server respects client preference, got ${pair.clientEngine.session.cipherSuite}",
                pair.clientEngine.session.cipherSuite.contains("AES_128_GCM"),
            )
            // Verify bidirectional encrypted round-trip after negotiation.
            val payload = ByteArray(1234) { (it * 17).toByte() }
            pair.client.send(AapChannel.INPUT, AapId.INPUT_REPORT, payload)
            val received = pair.server.receive()
            assertEquals(AapChannel.INPUT, received.channel)
            assertEquals(AapId.INPUT_REPORT, received.id)
            assertArrayEquals(payload, received.body)
        } finally {
            pair.close()
        }
    }

    @Test
    fun varintAndSliceProtoParseMatchProtoWriterAcrossBoundaries() {
        val values = longArrayOf(
            0L, 1L, 127L, 128L, 16383L, 16384L, (1L shl 21) - 1, 1L shl 21,
            Int.MAX_VALUE.toLong(), Int.MIN_VALUE.toLong(), Long.MAX_VALUE, -1L, Long.MIN_VALUE,
        )
        val scratch = ByteArray(32)
        for (v in values) {
            val expected = proto { int(1, v) }
            assertEquals("size for $v", expected.size - 1, varintSize(v))
            val endPos = writeVarint(scratch, 5, v)
            assertEquals("written bytes for $v", expected.size - 1, endPos - 5)
            assertArrayEquals("varint bytes for $v", expected.copyOfRange(1, expected.size), scratch.copyOfRange(5, endPos))

            // Verify ProtoMessage.parse with non-zero offset/length
            val padded = byteArrayOf(0x7F, 0x7F) + expected + byteArrayOf(0x7F)
            val parsed = ProtoMessage.parse(padded, 2, expected.size)
            assertEquals("parsed $v", v, parsed.long(1))
        }
    }

    @Test
    fun encodeTouchReportIntoMatchesProtoWriterBitForBit() {
        val events = listOf(
            WireFormat.TouchEvent(WireFormat.TOUCH_ACTION_DOWN, 0, listOf(WireFormat.TouchPointer(0, 0, 0))),
            WireFormat.TouchEvent(WireFormat.TOUCH_ACTION_MOVE, 0, listOf(WireFormat.TouchPointer(0, 32768, 16384))),
            WireFormat.TouchEvent(WireFormat.TOUCH_ACTION_UP, 0, listOf(WireFormat.TouchPointer(1, 65535, 65535))),
            WireFormat.TouchEvent(
                WireFormat.TOUCH_ACTION_POINTER_DOWN,
                1,
                listOf(
                    WireFormat.TouchPointer(0, 0, 65535),
                    WireFormat.TouchPointer(3, 32768, 0),
                    WireFormat.TouchPointer(127, 65535, 65535),
                    WireFormat.TouchPointer(200, 12345, 54321),
                    WireFormat.TouchPointer(999, 65535, 1),
                ),
            ),
            // Out-of-range coordinates clamp identically to 0..65535
            WireFormat.TouchEvent(WireFormat.TOUCH_ACTION_MOVE, 0, listOf(WireFormat.TouchPointer(0, -100, 99999))),
        )
        val timestamps = longArrayOf(0L, 123456789L, System.nanoTime(), Long.MAX_VALUE)
        val actions = intArrayOf(0, 1, 2, 5, 6)

        for (event in events) {
            for (ts in timestamps) {
                for (action in actions) {
                    val expected = proto {
                        int(1, ts)
                        message(3) {
                            for (p in event.pointers) {
                                message(1) {
                                    int(1, AapSession.scaleCoord(p.xNorm, 1920))
                                    int(2, AapSession.scaleCoord(p.yNorm, 1080))
                                    int(3, p.pointerId)
                                }
                            }
                            int(2, event.actionIndex)
                            int(3, action)
                        }
                    }
                    val size = AapSession.touchReportSize(ts, action, event, 1920, 1080)
                    assertEquals(expected.size, size)

                    val buf = ByteArray(size + 12) { 0x33 }
                    val written = AapSession.encodeTouchReportInto(buf, 5, ts, action, event, 1920, 1080)
                    assertEquals(expected.size, written)
                    assertArrayEquals(expected, buf.copyOfRange(5, 5 + written))
                    assertEquals(0x33.toByte(), buf[4])
                    assertEquals(0x33.toByte(), buf[5 + written])

                    if (event.pointers.size == 1) {
                        val singleBuf = ByteArray(64) { 0x22 }
                        val singleWritten = AapSession.encodeSinglePointerTouchInto(
                            singleBuf, 3, ts, action, event.actionIndex, event.pointers[0], 1920, 1080,
                        )
                        assertEquals(expected.size, singleWritten)
                        assertArrayEquals(expected, singleBuf.copyOfRange(3, 3 + singleWritten))
                    }
                }
            }
        }
    }

    @Test
    fun zeroCopyReceiveReassemblesLargeMultiFragmentAndInterleavedChannelsWithHeadroom() {
        val pair = createConnectedPair(serverRespectsClientOrder = false)
        try {
            val client = pair.client
            val server = pair.server
            val largeVideo = ByteArray(140_000) { ((it * 31 + 7) and 0xFF).toByte() }
            val controlPing = proto { int(1, 123456789L) }

            val sender = Thread {
                server.send(AapChannel.VIDEO, AapId.MEDIA_DATA, largeVideo)
                server.send(AapConnection.CONTROL_CHANNEL, AapId.PING_REQUEST, controlPing)
                val padded = ByteArray(20 + 40_000) { ((it * 13) and 0xFF).toByte() }
                server.send(AapChannel.VIDEO, AapId.MEDIA_DATA, padded, 10, 40_000)
                // Batched sendNoFlush + flush
                server.sendNoFlush(AapChannel.INPUT, AapId.INPUT_REPORT, byteArrayOf(1, 2, 3), 0, 3)
                server.sendNoFlush(AapChannel.INPUT, AapId.INPUT_REPORT, byteArrayOf(4, 5, 6, 7), 0, 4)
                server.flush()
            }.apply { isDaemon = true; start() }

            val msg = ReusableAapMessage()
            client.receiveInto(msg)
            assertEquals(AapChannel.VIDEO, msg.channel)
            assertEquals(AapId.MEDIA_DATA, msg.id)
            assertTrue("headroom >= 18", msg.bodyOffset >= WireFormat.VIDEO_HEADER_SIZE + 2)
            assertEquals(largeVideo.size, msg.bodyLength)
            assertArrayEquals(largeVideo, msg.copyBody())

            client.receiveInto(msg)
            assertEquals(AapConnection.CONTROL_CHANNEL, msg.channel)
            assertEquals(AapId.PING_REQUEST, msg.id)
            assertEquals(123456789L, ProtoMessage.parse(msg.buffer, msg.bodyOffset, msg.bodyLength).long(1))

            client.receiveInto(msg)
            assertEquals(AapChannel.VIDEO, msg.channel)
            assertEquals(40_000, msg.bodyLength)
            val expectedSlice = ByteArray(40_000) { (((it + 10) * 13) and 0xFF).toByte() }
            assertArrayEquals(expectedSlice, msg.copyBody())

            client.receiveInto(msg)
            assertArrayEquals(byteArrayOf(1, 2, 3), msg.copyBody())
            client.receiveInto(msg)
            assertArrayEquals(byteArrayOf(4, 5, 6, 7), msg.copyBody())
            sender.join(5_000)
        } finally {
            pair.close()
        }
    }

    @Test
    fun onVideoBufferProvidesWritableHeadroomForPFramesKeyframesAndPrependedCodecConfig() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val received = LinkedBlockingQueue<WireFormat.VideoFrame>()
        val touchSendThreadPriority = AtomicInteger(-1)
        val touchCount = AtomicInteger(0)
        val touchesDone = CountDownLatch(1100)
        val sessionEnded = CountDownLatch(1)
        val errorRef = AtomicReference<Throwable?>(null)

        val config = AapVideoConfig(AapResolution.P1080)
        val seq = AtomicInteger(0)
        val listener = object : AapSession.Listener {
            override fun onStatus(message: String) = Unit
            override fun onVideo(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) {
                errorRef.set(AssertionError("Expected onVideoBuffer to be called instead of onVideo"))
            }

            override fun onVideoBuffer(
                buffer: ByteArray,
                payloadOffset: Int,
                payloadLength: Int,
                timestampUs: Long,
                isKeyframe: Boolean,
            ) {
                assertTrue(
                    "payloadOffset=$payloadOffset must leave >= ${WireFormat.VIDEO_HEADER_SIZE}B headroom",
                    payloadOffset >= WireFormat.VIDEO_HEADER_SIZE,
                )
                val headerOffset = payloadOffset - WireFormat.VIDEO_HEADER_SIZE
                WireFormat.writeVideoHeader(
                    out = buffer,
                    offset = headerOffset,
                    flags = if (isKeyframe) WireFormat.FLAG_VIDEO_KEYFRAME else 0,
                    seq = seq.getAndIncrement() and 0xFFFF,
                    timestampUs = timestampUs,
                    width = config.width,
                    height = config.height,
                )
                val wireBytes = buffer.copyOfRange(headerOffset, payloadOffset + payloadLength)
                received.add(WireFormat.decodeVideoFrame(wireBytes))
            }

            override fun onTouchSent(delayMs: Double) {
                touchSendThreadPriority.compareAndSet(-1, Thread.currentThread().priority)
                touchCount.incrementAndGet()
                touchesDone.countDown()
            }

            override fun onEnded(reason: String, byUser: Boolean) {
                sessionEnded.countDown()
            }
        }

        val session = AapSession(identity, config, listener, port = server.localPort)
        session.start()

        val phone = server.accept()
        phone.soTimeout = 10_000
        try {
            val engine = phoneTls.createSSLEngine().apply {
                useClientMode = false
                needClientAuth = true
            }
            val link = AapConnection(engine, phone.getInputStream(), phone.getOutputStream())
            assertEquals(AapId.VERSION_REQUEST, link.receive().id)
            link.sendPlain(AapId.VERSION_RESPONSE, byteArrayOf(0, 1, 0, 7, 0, 0))
            link.handshake()
            assertEquals(AapId.AUTH_COMPLETE, link.receive().id)

            // Setup video
            link.send(AapChannel.VIDEO, AapId.CHANNEL_OPEN_REQUEST, proto { int(1, 0).int(2, AapChannel.VIDEO) }, control = true)
            assertEquals(AapId.CHANNEL_OPEN_RESPONSE, link.receive().id)
            link.send(AapChannel.VIDEO, AapId.MEDIA_SETUP, proto { int(1, 3) })
            val mediaCfg = ProtoMessage.parse(link.receive().body)
            assertEquals(2, mediaCfg.int(1))
            assertEquals(AapSession.VIDEO_WINDOW, mediaCfg.int(2))
            assertEquals(AapId.VIDEO_FOCUS_NOTIFICATION, link.receive().id)

            // Start session 7, send codec config
            link.send(AapChannel.VIDEO, AapId.MEDIA_START, proto { int(1, 7).int(2, 0) })
            link.send(AapChannel.VIDEO, AapId.MEDIA_CODEC_CONFIG, CODEC_CONFIG)
            assertEquals(7, ProtoMessage.parse(link.receive().body).int(1))

            // 1. Keyframe WITHOUT SPS/PPS -> must prepend CODEC_CONFIG in keyframeBuf with 16B headroom
            val idrOnly = byteArrayOf(0, 0, 0, 1, 0x65) + ByteArray(40_000) { 0x42 }
            link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, tsPrefix(1001L) + idrOnly)
            assertEquals(7, ProtoMessage.parse(link.receive().body).int(1))
            val frame1 = received.poll(5, TimeUnit.SECONDS)!!
            assertTrue(frame1.isKeyframe)
            assertEquals(1001L, frame1.timestampUs)
            assertArrayEquals(CODEC_CONFIG + idrOnly, frame1.payload)

            // 2. Keyframe WITH inline SPS/PPS -> must NOT double-prepend
            val idrWithSps = CODEC_CONFIG + byteArrayOf(0, 0, 0, 1, 0x65) + ByteArray(20_000) { 0x33 }
            link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, tsPrefix(2002L) + idrWithSps)
            assertEquals(7, ProtoMessage.parse(link.receive().body).int(1))
            val frame2 = received.poll(5, TimeUnit.SECONDS)!!
            assertTrue(frame2.isKeyframe)
            assertEquals(2002L, frame2.timestampUs)
            assertArrayEquals(idrWithSps, frame2.payload)

            // 3. Switch session ID to 99 -> cached MEDIA_ACK must update!
            link.send(AapChannel.VIDEO, AapId.MEDIA_START, proto { int(1, 99).int(2, 0) })
            val pFrame = byteArrayOf(0, 0, 0, 1, 0x41) + ByteArray(50_000) { 0x21 }
            link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, tsPrefix(3003L) + pFrame)
            assertEquals(99, ProtoMessage.parse(link.receive().body).int(1))
            val frame3 = received.poll(5, TimeUnit.SECONDS)!!
            assertEquals(false, frame3.isKeyframe)
            assertEquals(3003L, frame3.timestampUs)
            assertArrayEquals(pFrame, frame3.payload)

            // 4. Burst 1100 touches (> initial ring capacity 1024) + verify FIFO order & overflow multi-pointer touch!
            val receivedTouches = LinkedBlockingQueue<Int>()
            val readerDone = CountDownLatch(1)
            val touchReader = Thread {
                try {
                    repeat(1100) {
                        val m = link.receive()
                        assertEquals(AapChannel.INPUT, m.channel)
                        assertEquals(AapId.INPUT_REPORT, m.id)
                        val pt = ProtoMessage.parse(m.body).message(3)!!.messages(1).first()
                        receivedTouches.add(pt.int(3)!!)
                    }
                } finally {
                    readerDone.countDown()
                }
            }.apply { isDaemon = true; start() }

            for (i in 0 until 1100) {
                val pointers = if (i == 500) {
                    // 6 pointers forces >64B overflow slot path
                    (0 until 6).map { p -> WireFormat.TouchPointer(i + p, 32768, 16384) }
                } else {
                    listOf(WireFormat.TouchPointer(i, 32768, 16384))
                }
                session.sendTouch(WireFormat.TouchEvent(WireFormat.TOUCH_ACTION_MOVE, 0, pointers))
            }
            assertTrue("touches sent", touchesDone.await(10, TimeUnit.SECONDS))
            assertTrue("touches received", readerDone.await(10, TimeUnit.SECONDS))
            assertEquals(Thread.MAX_PRIORITY, touchSendThreadPriority.get())
            for (i in 0 until 1100) {
                assertEquals("FIFO order at $i", i, receivedTouches.poll())
            }

            errorRef.get()?.let { throw it }

            session.stop()
            assertEquals(AapId.BYEBYE_REQUEST, link.receive().id)
            link.send(0, AapId.BYEBYE_RESPONSE, ByteArray(0))
            assertTrue("session ended", sessionEnded.await(5, TimeUnit.SECONDS))
            touchReader.join(2_000)
        } finally {
            runCatching { phone.close() }
            runCatching { server.close() }
        }
    }

    @Test(expected = IOException::class)
    fun fragmentWithoutStartThrowsIoException() {
        val rawIn = PipedInputStream(4096)
        val rawOut = PipedOutputStream(rawIn)
        val engine = identity.engine()
        val conn = AapConnection(engine, rawIn, PipedOutputStream())
        // channel=2, flags=FLAG_LAST only (missing FLAG_FIRST), length=2, body=00 00
        rawOut.write(byteArrayOf(2, 0x02, 0, 2, 0, 0))
        rawOut.flush()
        conn.receive()
    }

    @Test
    fun interleavedControlFrameDoesNotCorruptInFlightVideoReassembly() {
        val rawIn = PipedInputStream(4096)
        val rawOut = PipedOutputStream(rawIn)
        val engine = identity.engine()
        val conn = AapConnection(engine, rawIn, PipedOutputStream())

        // Video channel 2, fragment 1 (FIRST only, unencrypted): total=6, id=0x0000, body[0..1]=0xAA,0xBB
        rawOut.write(byteArrayOf(2, 0x01, 0, 4, 0, 0, 0, 6, 0x00, 0x00, 0xAA.toByte(), 0xBB.toByte()))
        // Control channel 0, complete frame (FIRST|LAST, unencrypted): id=0x000B (PING), body=0x42
        rawOut.write(byteArrayOf(0, 0x03, 0, 3, 0x00, 0x0B, 0x42))
        // Video channel 2, fragment 2 (LAST only, unencrypted): body[2..3]=0xCC,0xDD
        rawOut.write(byteArrayOf(2, 0x02, 0, 2, 0xCC.toByte(), 0xDD.toByte()))
        rawOut.flush()

        val msg = ReusableAapMessage()
        conn.receiveInto(msg)
        assertEquals(0, msg.channel)
        assertEquals(AapId.PING_REQUEST, msg.id)
        assertArrayEquals(byteArrayOf(0x42), msg.copyBody())

        conn.receiveInto(msg)
        assertEquals(2, msg.channel)
        assertEquals(AapId.MEDIA_DATA, msg.id)
        assertArrayEquals(byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(), 0xDD.toByte()), msg.copyBody())
    }

    @Test
    fun stalledPeerNeverDeadlocksTouchVideoOrStop() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).apply {
            receiveBufferSize = 4096
        }
        val videoFramesReceived = AtomicInteger(0)
        val allVideoReceived = CountDownLatch(200)
        val sessionEnded = CountDownLatch(1)
        val endReason = AtomicReference<String?>(null)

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
                videoFramesReceived.incrementAndGet()
                allVideoReceived.countDown()
            }

            override fun onEnded(reason: String, byUser: Boolean) {
                endReason.set(reason)
                sessionEnded.countDown()
            }
        }

        val session = AapSession(identity, AapVideoConfig(AapResolution.P720), listener, port = server.localPort)
        session.start()

        val phone = server.accept()
        phone.soTimeout = 10_000
        try {
            val engine = phoneTls.createSSLEngine().apply {
                useClientMode = false
                needClientAuth = true
            }
            val link = AapConnection(engine, phone.getInputStream(), phone.getOutputStream())
            assertEquals(AapId.VERSION_REQUEST, link.receive().id)
            link.sendPlain(AapId.VERSION_RESPONSE, byteArrayOf(0, 1, 0, 7, 0, 0))
            link.handshake()
            assertEquals(AapId.AUTH_COMPLETE, link.receive().id)

            link.send(AapChannel.VIDEO, AapId.CHANNEL_OPEN_REQUEST, proto { int(1, 0).int(2, AapChannel.VIDEO) }, control = true)
            assertEquals(AapId.CHANNEL_OPEN_RESPONSE, link.receive().id)
            link.send(AapChannel.VIDEO, AapId.MEDIA_SETUP, proto { int(1, 3) })
            assertEquals(AapId.MEDIA_CONFIG, link.receive().id)
            assertEquals(AapId.VIDEO_FOCUS_NOTIFICATION, link.receive().id)
            link.send(AapChannel.VIDEO, AapId.MEDIA_START, proto { int(1, 1).int(2, 0) })
            link.send(AapChannel.VIDEO, AapId.MEDIA_CODEC_CONFIG, CODEC_CONFIG)
            assertEquals(AapId.MEDIA_ACK, link.receive().id)

            // From here on, the peer STOPS reading TCP completely.
            // Blast 6,000 5-pointer touches (>800KB ciphertext + >2048 ring slots) to wedge rawOutput.write() and fill the ring.
            val fivePointers = (0 until 5).map { WireFormat.TouchPointer(it, 32768, 16384) }
            val moveEvent = WireFormat.TouchEvent(WireFormat.TOUCH_ACTION_MOVE, 0, fivePointers)
            val downEvent = WireFormat.TouchEvent(WireFormat.TOUCH_ACTION_DOWN, 0, fivePointers)
            val upEvent = WireFormat.TouchEvent(WireFormat.TOUCH_ACTION_UP, 0, fivePointers)

            val blastStart = System.nanoTime()
            repeat(6_000) { i ->
                session.sendTouch(moveEvent)
                // Also exercise bounded discrete touch events once ring is saturated.
                if (i == 5_998) session.sendTouch(downEvent)
                if (i == 5_999) session.sendTouch(upEvent)
            }
            val blastMs = (System.nanoTime() - blastStart) / 1_000_000
            assertTrue("sendTouch blast should never hang (took ${blastMs}ms)", blastMs < 2_000)

            // Meanwhile phone sends 200 video frames; tesmaps-aap must keep reading without blocking on ACK enqueue.
            val pFrame = tsPrefix(10L) + byteArrayOf(0, 0, 0, 1, 0x41, 0x22, 0x33)
            repeat(200) { link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, pFrame) }
            assertTrue(
                "receive thread deadlocked on ACKs (received ${videoFramesReceived.get()}/200)",
                allVideoReceived.await(3, TimeUnit.SECONDS),
            )

            // stop() must not block and independent watchdog must terminate the session cleanly within < 3s.
            val stopStart = System.nanoTime()
            session.stop("stalled-peer-stop")
            val stopCallMs = (System.nanoTime() - stopStart) / 1_000_000
            assertTrue("stop() call blocked for ${stopCallMs}ms", stopCallMs < 500)
            assertTrue("session did not terminate cleanly within 3s", sessionEnded.await(3, TimeUnit.SECONDS))
            assertEquals("stalled-peer-stop", endReason.get())
        } finally {
            runCatching { phone.close() }
            runCatching { server.close() }
        }
    }

    @Test
    fun mediaCodecConfigAndMediaDataAcksPreserveStrictSessionOrderAndPriorityByeBye() {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val sessionEnded = CountDownLatch(1)
        val listener = object : AapSession.Listener {
            override fun onStatus(message: String) = Unit
            override fun onVideo(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) = Unit
            override fun onEnded(reason: String, byUser: Boolean) { sessionEnded.countDown() }
        }
        val session = AapSession(identity, AapVideoConfig(AapResolution.P720), listener, port = server.localPort)
        session.start()

        val phone = server.accept()
        phone.soTimeout = 10_000
        try {
            val engine = phoneTls.createSSLEngine().apply {
                useClientMode = false
                needClientAuth = true
            }
            val link = AapConnection(engine, phone.getInputStream(), phone.getOutputStream())
            assertEquals(AapId.VERSION_REQUEST, link.receive().id)
            link.sendPlain(AapId.VERSION_RESPONSE, byteArrayOf(0, 1, 0, 7, 0, 0))
            link.handshake()
            assertEquals(AapId.AUTH_COMPLETE, link.receive().id)

            link.send(AapChannel.VIDEO, AapId.CHANNEL_OPEN_REQUEST, proto { int(1, 0).int(2, AapChannel.VIDEO) }, control = true)
            assertEquals(AapId.CHANNEL_OPEN_RESPONSE, link.receive().id)
            link.send(AapChannel.VIDEO, AapId.MEDIA_SETUP, proto { int(1, 3) })
            assertEquals(AapId.MEDIA_CONFIG, link.receive().id)
            assertEquals(AapId.VIDEO_FOCUS_NOTIFICATION, link.receive().id)

            // Back-to-back stream restart without awaiting intermediate ACKs:
            // session 7 MEDIA_CODEC_CONFIG + MEDIA_DATA, then session 99 MEDIA_CODEC_CONFIG + MEDIA_DATA.
            val pFrame = tsPrefix(1L) + byteArrayOf(0, 0, 0, 1, 0x41, 0x11)
            link.send(AapChannel.VIDEO, AapId.MEDIA_START, proto { int(1, 7).int(2, 0) })
            link.send(AapChannel.VIDEO, AapId.MEDIA_CODEC_CONFIG, CODEC_CONFIG)
            link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, pFrame)
            link.send(AapChannel.VIDEO, AapId.MEDIA_START, proto { int(1, 99).int(2, 0) })
            link.send(AapChannel.VIDEO, AapId.MEDIA_CODEC_CONFIG, CODEC_CONFIG)
            link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, pFrame)

            val ackSessions = List(4) {
                val m = link.receive()
                assertEquals(AapChannel.VIDEO, m.channel)
                assertEquals(AapId.MEDIA_ACK, m.id)
                ProtoMessage.parse(m.body).int(1)
            }
            assertEquals(listOf(7, 7, 99, 99), ackSessions)

            // Queue a touch burst then immediately stop(): priority BYEBYE_REQUEST must arrive cleanly.
            val move = WireFormat.TouchEvent(WireFormat.TOUCH_ACTION_MOVE, 0, listOf(WireFormat.TouchPointer(0, 32768, 16384)))
            repeat(300) { session.sendTouch(move) }
            session.stop()

            var sawByeBye = false
            var touchesBeforeByeBye = 0
            while (!sawByeBye) {
                val m = link.receive()
                if (m.channel == 0 && m.id == AapId.BYEBYE_REQUEST) {
                    sawByeBye = true
                } else {
                    assertEquals(AapId.INPUT_REPORT, m.id)
                    touchesBeforeByeBye++
                }
            }
            assertTrue("Expected BYEBYE_REQUEST", sawByeBye)
            link.send(0, AapId.BYEBYE_RESPONSE, ByteArray(0))
            assertTrue("Session should end cleanly", sessionEnded.await(5, TimeUnit.SECONDS))
        } finally {
            runCatching { phone.close() }
            runCatching { server.close() }
        }
    }

    private fun tsPrefix(ts: Long): ByteArray = ByteArray(8) { (ts ushr (56 - 8 * it)).toByte() }

    private class ConnectedPair(
        val client: AapConnection,
        val server: AapConnection,
        val clientEngine: javax.net.ssl.SSLEngine,
        private val serverSock: ServerSocket,
        private val cSock: java.net.Socket,
        private val sSock: java.net.Socket,
    ) {
        fun close() {
            runCatching { cSock.close() }
            runCatching { sSock.close() }
            runCatching { serverSock.close() }
        }
    }

    private fun createConnectedPair(serverRespectsClientOrder: Boolean, preferAes128: Boolean = false): ConnectedPair {
        val serverSock = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val cSock = java.net.Socket(InetAddress.getLoopbackAddress(), serverSock.localPort).apply {
            tcpNoDelay = true
            soTimeout = 10_000
        }
        val sSock = serverSock.accept().apply {
            tcpNoDelay = true
            soTimeout = 10_000
        }

        val freshIdentity = if (serverRespectsClientOrder) HeadUnitIdentity.load(folder.root)!! else identity
        val clientEngine = freshIdentity.engine(preferAes128)
        val serverEngine = phoneTls.createSSLEngine().apply {
            useClientMode = false
            needClientAuth = true
            if (serverRespectsClientOrder) {
                sslParameters = sslParameters.apply { useCipherSuitesOrder = false }
            }
        }
        val client = AapConnection(clientEngine, cSock.getInputStream(), cSock.getOutputStream())
        val server = AapConnection(serverEngine, sSock.getInputStream(), sSock.getOutputStream())

        val serverErr = AtomicReference<Throwable?>(null)
        val serverThread = Thread {
            try {
                server.handshake()
            } catch (t: Throwable) {
                serverErr.set(t)
            }
        }.apply { isDaemon = true; start() }

        client.handshake()
        serverThread.join(10_000)
        serverErr.get()?.let { throw it }
        return ConnectedPair(client, server, clientEngine, serverSock, cSock, sSock)
    }

    companion object {
        private val CODEC_CONFIG = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x2A, 0, 0, 0, 1, 0x68, 0xCE.toByte())

        @ClassRule
        @JvmField
        val folder = TemporaryFolder()
        private lateinit var identity: HeadUnitIdentity
        private lateinit var phoneTls: SSLContext

        @BeforeClass
        @JvmStatic
        fun makeCertificates() {
            val store = File(folder.root, "zero.p12")
            val password = "throwaway"
            val keytool = File(System.getProperty("java.home"), "bin/keytool").path
            val proc = ProcessBuilder(
                keytool, "-genkeypair", "-alias", "t", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=zero",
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
            val trust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("t", keys.getCertificate("t")) })
            }
            phoneTls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, trust.trustManagers, null) }
        }
    }
}
