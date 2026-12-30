package com.tesmaps.aap

import com.tesmaps.net.AnnexBHelper
import com.tesmaps.net.WireFormat
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.management.ManagementFactory
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Frozen shared benchmark for AAP video ingestion, Annex-B NALU classification, and touch dispatch.
 * Run with `-Dtesmaps.bench=true`.
 */
class AapPerfBenchmark {

    private fun threadAllocBytes(): Long {
        val bean = ManagementFactory.getThreadMXBean()
        return if (bean is com.sun.management.ThreadMXBean && bean.isThreadAllocatedMemorySupported) {
            bean.getCurrentThreadAllocatedBytes()
        } else {
            -1L
        }
    }

    private fun makeRealisticH264Frame(size: Int, isKeyframe: Boolean): ByteArray {
        val out = ByteArray(size) { ((it * 131 + 17) and 0xFF).toByte() }
        // Ensure no accidental 0x00 0x00 0x01 start codes inside synthetic slice payload
        for (i in 0 until size) {
            if (out[i] == 0.toByte()) out[i] = 0x11
        }
        var pos = 0
        // Optional AUD NALU (type 9)
        out[pos++] = 0; out[pos++] = 0; out[pos++] = 0; out[pos++] = 1; out[pos++] = 0x09; out[pos++] = 0x10
        if (isKeyframe) {
            // SPS (type 7) + PPS (type 8) + IDR (type 5)
            out[pos++] = 0; out[pos++] = 0; out[pos++] = 0; out[pos++] = 1; out[pos++] = 0x67; out[pos++] = 0x42; out[pos++] = 0x00; out[pos++] = 0x2A
            out[pos++] = 0; out[pos++] = 0; out[pos++] = 0; out[pos++] = 1; out[pos++] = 0x68; out[pos++] = 0xCE.toByte(); out[pos++] = 0x3C; out[pos++] = 0x80.toByte()
            out[pos++] = 0; out[pos++] = 0; out[pos++] = 0; out[pos++] = 1; out[pos++] = 0x65
        } else {
            // Non-IDR P-slice (type 1)
            out[pos++] = 0; out[pos++] = 0; out[pos++] = 0; out[pos++] = 1; out[pos++] = 0x41
        }
        return out
    }

    private fun benchEnabled(): Boolean =
        System.getenv("TESMAPS_BENCH") == "1" || System.getProperty("tesmaps.bench") == "true"

    @Test
    fun benchmarkAnnexBClassify() {
        assumeTrue(benchEnabled())
        val pFrame = makeRealisticH264Frame(65_536, isKeyframe = false)
        val iFrame = makeRealisticH264Frame(120_000, isKeyframe = true)

        // Warmup
        var sink = 0
        repeat(500) { idx ->
            val f = if (idx % 60 == 0) iFrame else pFrame
            val types = AnnexBHelper.findNalus(f)
            if (types.any { it.naluType == AnnexBHelper.NALU_TYPE_IDR }) sink++
        }

        val iterations = 4_000
        val allocBefore = threadAllocBytes()
        val t0 = System.nanoTime()
        repeat(iterations) { idx ->
            val f = if (idx % 60 == 0) iFrame else pFrame
            // Benchmark the exact classification primitive used on the hot path
            if (AnnexBHelper.containsIdr(f)) sink++
        }
        val elapsedNs = System.nanoTime() - t0
        val allocAfter = threadAllocBytes()
        val nsPerFrame = elapsedNs.toDouble() / iterations
        val allocPerFrame = if (allocBefore >= 0) (allocAfter - allocBefore).toDouble() / iterations else -1.0
        println(
            """BENCH_JSON:{"suite":"annexb_classify","iterations":$iterations,"ns_per_frame":${"%.1f".format(nsPerFrame)},"alloc_bytes_per_frame":${"%.1f".format(allocPerFrame)},"sink":$sink}"""
        )
    }

    @Test
    fun benchmarkAapVideoPipelineAndTouch() {
        assumeTrue(benchEnabled())
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val warmupFrames = 120
        val measuredFrames = 600
        val totalFrames = warmupFrames + measuredFrames
        val frameSize = 60_000 // ~29 Mbps @ 60fps stress, realistic 1080p60 high-motion frame

        val pFrame = makeRealisticH264Frame(frameSize, isKeyframe = false)
        val iFrame = makeRealisticH264Frame(frameSize, isKeyframe = true)

        val recvCount = AtomicInteger(0)
        val startNs = AtomicLong(0L)
        val startAlloc = AtomicLong(0L)
        val endNs = AtomicLong(0L)
        val endAlloc = AtomicLong(0L)
        val bytesReceived = AtomicLong(0L)
        val done = CountDownLatch(1)

        val touchDelays = DoubleArray(500)
        val touchIdx = AtomicInteger(0)
        val touchesDone = CountDownLatch(touchDelays.size)

        val seq = AtomicInteger(0)
        val config = AapVideoConfig(AapResolution.P1080)

        val listener = object : AapSession.Listener {
            override fun onStatus(message: String) = Unit

            override fun onVideo(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) {
                val frame = WireFormat.encodeVideoFrame(
                    flags = if (isKeyframe) WireFormat.FLAG_VIDEO_KEYFRAME else 0,
                    seq = seq.getAndIncrement() and 0xFFFF,
                    timestampUs = timestampUs,
                    width = config.width,
                    height = config.height,
                    payload = annexB,
                )
                recordFrame(frame.size)
            }

            override fun onVideoBuffer(
                buffer: ByteArray,
                payloadOffset: Int,
                payloadLength: Int,
                timestampUs: Long,
                isKeyframe: Boolean,
            ) {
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
                recordFrame(payloadLength + WireFormat.VIDEO_HEADER_SIZE)
            }

            private fun recordFrame(wireLen: Int) {
                val c = recvCount.incrementAndGet()
                if (c == warmupFrames) {
                    startAlloc.set(threadAllocBytes())
                    startNs.set(System.nanoTime())
                } else if (c > warmupFrames) {
                    bytesReceived.addAndGet(wireLen.toLong())
                    if (c == totalFrames) {
                        endNs.set(System.nanoTime())
                        endAlloc.set(threadAllocBytes())
                        done.countDown()
                    }
                }
            }

            override fun onTouchSent(delayMs: Double) {
                val i = touchIdx.getAndIncrement()
                if (i < touchDelays.size) {
                    touchDelays[i] = delayMs
                    touchesDone.countDown()
                }
            }

            override fun onEnded(reason: String, byUser: Boolean) = Unit
        }

        val session = AapSession(identity, config, listener, port = server.localPort)
        session.start()

        val phone = server.accept()
        phone.tcpNoDelay = true
        phone.soTimeout = 30_000
        val engine = phoneTls.createSSLEngine().apply {
            useClientMode = false
            needClientAuth = true
        }
        val link = AapConnection(engine, phone.getInputStream(), phone.getOutputStream())
        link.receive() // VERSION_REQUEST
        link.sendPlain(AapId.VERSION_RESPONSE, byteArrayOf(0, 1, 0, 7, 0, 0))
        link.handshake()
        link.receive() // AUTH_COMPLETE

        // Setup video channel
        link.send(AapChannel.VIDEO, AapId.CHANNEL_OPEN_REQUEST, proto { int(1, 0).int(2, AapChannel.VIDEO) }, control = true)
        link.receive()
        link.send(AapChannel.VIDEO, AapId.MEDIA_SETUP, proto { int(1, 3) })
        link.receive() // MEDIA_CONFIG
        link.receive() // VIDEO_FOCUS_NOTIFICATION
        link.send(AapChannel.VIDEO, AapId.MEDIA_START, proto { int(1, 1).int(2, 0) })
        link.send(AapChannel.VIDEO, AapId.MEDIA_CODEC_CONFIG, CODEC_CONFIG)
        link.receive() // ACK

        // Drain ACKs & touches concurrently on phone side
        val drainStop = CountDownLatch(1)
        val drainThread = Thread {
            try {
                while (drainStop.count > 0) {
                    link.receive()
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true; start() }

        // Pre-build payloads (8B timestamp + Annex-B) outside measurement
        val iPayload = ByteArray(8 + iFrame.size).also { System.arraycopy(iFrame, 0, it, 8, iFrame.size) }
        val pPayload = ByteArray(8 + pFrame.size).also { System.arraycopy(pFrame, 0, it, 8, pFrame.size) }

        val gcBefore = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount }
        val gcTimeBefore = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime }

        for (i in 0 until totalFrames) {
            val payload = if (i % 60 == 0) iPayload else pPayload
            link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, payload)
        }
        check(done.await(30, TimeUnit.SECONDS)) { "Timed out waiting for AAP frames (got ${recvCount.get()})" }

        val gcAfter = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionCount }
        val gcTimeAfter = ManagementFactory.getGarbageCollectorMXBeans().sumOf { it.collectionTime }

        // Measure touch dispatch latency & allocs
        val touchEvent = WireFormat.TouchEvent(
            WireFormat.TOUCH_ACTION_MOVE,
            0,
            listOf(WireFormat.TouchPointer(0, 32768, 16384)),
        )
        repeat(100) { session.sendTouch(touchEvent) }
        Thread.sleep(50)
        touchIdx.set(0)
        val touchAllocBefore = threadAllocBytes()
        val touchStartNs = System.nanoTime()
        repeat(touchDelays.size) { session.sendTouch(touchEvent) }
        check(touchesDone.await(10, TimeUnit.SECONDS)) { "Timed out waiting for touches" }
        val touchElapsedNs = System.nanoTime() - touchStartNs
        val touchAllocAfter = threadAllocBytes()

        drainStop.countDown()
        session.stop()
        runCatching { phone.close() }
        runCatching { server.close() }

        val elapsedNs = (endNs.get() - startNs.get()).coerceAtLeast(1L)
        val usPerFrame = elapsedNs / 1000.0 / measuredFrames
        val fps = measuredFrames * 1e9 / elapsedNs
        val mbps = (bytesReceived.get() * 8.0) / (elapsedNs / 1e3)
        val allocBytesPerFrame = if (startAlloc.get() >= 0) {
            (endAlloc.get() - startAlloc.get()).toDouble() / measuredFrames
        } else -1.0

        touchDelays.sort()
        val touchP50Ms = touchDelays[touchDelays.size / 2]
        val touchP95Ms = touchDelays[(touchDelays.size * 95) / 100]
        val touchCallerAlloc = if (touchAllocBefore >= 0) (touchAllocAfter - touchAllocBefore).toDouble() / touchDelays.size else -1.0

        println(
            """BENCH_JSON:{"suite":"aap_video_pipeline","frames":$measuredFrames,"frame_bytes":$frameSize,"us_per_frame":${"%.1f".format(usPerFrame)},"fps":${"%.1f".format(fps)},"throughput_mbps":${"%.1f".format(mbps)},"alloc_bytes_per_frame":${"%.1f".format(allocBytesPerFrame)},"gc_count":${gcAfter - gcBefore},"gc_time_ms":${gcTimeAfter - gcTimeBefore}}"""
        )
        println(
            """BENCH_JSON:{"suite":"aap_touch_send","touches":${touchDelays.size},"p50_ms":${"%.3f".format(touchP50Ms)},"p95_ms":${"%.3f".format(touchP95Ms)},"caller_us_per_touch":${"%.2f".format(touchElapsedNs / 1000.0 / touchDelays.size)},"caller_alloc_bytes_per_touch":${"%.1f".format(touchCallerAlloc)}}"""
        )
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
            if (System.getenv("TESMAPS_BENCH") != "1" && System.getProperty("tesmaps.bench") != "true") return
            val store = File(folder.root, "bench.p12")
            val password = "benchmark"
            val keytool = File(System.getProperty("java.home"), "bin/keytool").path
            val proc = ProcessBuilder(
                keytool, "-genkeypair", "-alias", "t", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=bench",
                "-storetype", "PKCS12", "-keystore", store.path, "-storepass", password,
            ).redirectErrorStream(true).start()
            check(proc.waitFor() == 0) { proc.inputStream.bufferedReader().readText() }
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
