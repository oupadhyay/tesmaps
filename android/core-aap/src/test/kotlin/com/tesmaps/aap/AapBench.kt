package com.tesmaps.aap

import com.tesmaps.net.WireFormat
import java.io.File
import java.io.InputStream
import java.lang.management.ManagementFactory
import java.lang.reflect.Proxy
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.KeyStore
import java.security.Provider
import java.security.Security
import java.util.Base64
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus

/**
 * Cost of one video frame from the socket to a finished wire frame, on the threads of [AapSession].
 *
 * Run it with `core-aap/bench.sh [commit]`. It uses only what commit 5210d32 has, so that the same file measures both
 * sides. The phone sends the next frame only after the last acknowledgement: that keeps one wake-up per frame, as in
 * a live stream. The work of the fake phone is on its own thread and does not count.
 */
object AapBench {
    private const val WARM_UP = 12_000
    private const val FRAMES = 3_000
    private const val RUNS = 5
    private const val KEYFRAME_EVERY = 300

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    private class Sample(val cpuNs: Long, val bytes: Long)

    /** CPU time and allocations so far of all threads whose name starts with [prefix]. */
    private fun sample(prefix: String): Sample {
        val ids = threads.getThreadInfo(threads.allThreadIds).filterNotNull().filter { it.threadName.startsWith(prefix) }.map { it.threadId }
        return Sample(ids.sumOf { maxOf(threads.getThreadCpuTime(it), 0) }, ids.sumOf { maxOf(threads.getThreadAllocatedBytes(it), 0) })
    }

    @JvmStatic
    fun main(args: Array<String>) {
        // Android's own TLS library, if bench.sh put it on the class path.
        runCatching { Class.forName("org.conscrypt.Conscrypt") }.onSuccess {
            Security.insertProviderAt(it.getMethod("newProvider").invoke(null) as Provider, 1)
        }
        val folder = Files.createTempDirectory("aap-bench").toFile()
        try {
            val certificates = Certificates(folder)
            println("${SSLContext.getInstance("TLS").provider.name}, java ${System.getProperty("java.version")}, ${certificates.pair().first.session.cipherSuite}, $RUNS runs of $FRAMES frames")
            report("TLS decryption only, in memory", tlsOnly(certificates))
            report("floor: socket, TLS, one ACK, no copies", floor(certificates))
            report("AapSession to wire frame", session(certificates, flowControl = false))
            if (hasFlowControl) report("the same with flow control", session(certificates, flowControl = true))
        } finally {
            folder.deleteRecursively()
        }
    }

    private fun report(name: String, runs: List<Sample>) {
        fun line(values: List<Double>) = values.sorted().let { "%8.1f (%.1f to %.1f)".format(it[it.size / 2], it.first(), it.last()) }
        println("%-42s us/frame %s   KB/frame %s".format(name, line(runs.map { it.cpuNs / 1e3 / FRAMES }), line(runs.map { it.bytes / 1024.0 / FRAMES })))
    }

    /** Access units as Android Auto sends them: 11 to 22 KB, sometimes a keyframe of 200 KB. */
    private class Frames {
        private val random = Random(1)
        private val pool = List(64) { unit(11_000 + random.nextInt(11_000), 0x41) }
        private val keyframe = unit(200_000, 0x65)
        private var next = 0

        /** Message id, timestamp and Annex-B, without start codes inside, as in a real stream. */
        private fun unit(size: Int, type: Int): ByteArray {
            val message = ByteArray(size).also(random::nextBytes)
            for (i in 1 until size) if (message[i - 1] == 0.toByte() && message[i] == 0.toByte()) message[i] = 3
            message.fill(0, 0, 13)
            message[13] = 1
            message[14] = type.toByte()
            return message
        }

        fun next(): ByteArray = if (next++ % KEYFRAME_EVERY == 0) keyframe else pool[next % pool.size]
    }

    /** One message as AAP frames, one TLS record in each. */
    private fun encode(engine: SSLEngine, message: ByteArray, out: ByteBuffer) {
        out.clear()
        var at = 0
        while (at < message.size) {
            val end = minOf(at + 0x4000, message.size)
            val first = at == 0
            val last = end == message.size
            out.put(AapChannel.VIDEO.toByte()).put((8 or (if (first) 1 else 0) or (if (last) 2 else 0)).toByte())
            val length = out.position()
            out.putShort(0)
            if (first && !last) out.putInt(message.size)
            val body = out.position()
            engine.wrap(ByteBuffer.wrap(message, at, end - at), out)
            out.putShort(length, (out.position() - body).toShort())
            at = end
        }
    }

    private fun measured(prefix: String, frame: (Int) -> Unit): List<Sample> {
        repeat(WARM_UP, frame)
        return List(RUNS) {
            val before = sample(prefix)
            repeat(FRAMES, frame)
            val after = sample(prefix)
            Sample(after.cpuNs - before.cpuNs, after.bytes - before.bytes)
        }
    }

    private fun tlsOnly(certificates: Certificates): List<Sample> {
        val (client, server) = certificates.pair()
        val frames = Frames()
        val wire = ByteBuffer.allocate(512 * 1024)
        val plain = ByteBuffer.allocate(512 * 1024)
        var cpu = 0L
        var bytes = 0L
        val self = Thread.currentThread().threadId()
        fun frame() {
            encode(server, frames.next(), wire)
            wire.flip()
            val cpuBefore = threads.currentThreadCpuTime
            val bytesBefore = threads.getThreadAllocatedBytes(self)
            unwrapFrames(client, wire, plain)
            bytes += threads.getThreadAllocatedBytes(self) - bytesBefore
            cpu += threads.currentThreadCpuTime - cpuBefore
        }
        repeat(WARM_UP) { frame() }
        return List(RUNS) {
            cpu = 0
            bytes = 0
            repeat(FRAMES) { frame() }
            Sample(cpu, bytes)
        }
    }

    /** Decrypts the AAP frames in [wire] into the same place of [plain] each time. */
    private fun unwrapFrames(client: SSLEngine, wire: ByteBuffer, plain: ByteBuffer) {
        plain.clear()
        val end = wire.limit()
        while (wire.position() < end) {
            val flags = wire.get(wire.position() + 1).toInt()
            val length = wire.getShort(wire.position() + 2).toInt() and 0xFFFF
            wire.position(wire.position() + if (flags and 3 == 1) 8 else 4)
            wire.limit(wire.position() + length)
            client.unwrap(wire, plain)
            wire.limit(end)
        }
    }

    /** The least that any receiver on this socket and this TLS engine has to do. */
    private fun floor(certificates: Certificates): List<Sample> {
        val (client, server) = certificates.pair()
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            val head = Socket(listener.inetAddress, listener.localPort).apply { tcpNoDelay = true }
            val phone = listener.accept().apply { tcpNoDelay = true }
            Thread({
                runCatching {
                    val input = head.getInputStream()
                    val net = ByteArray(512 * 1024)
                    val wire = ByteBuffer.wrap(net)
                    val plain = ByteBuffer.allocate(512 * 1024)
                    val ack = byteArrayOf(0x80.toByte(), 4, 8, 1, 16, 1)
                    val ackWire = ByteBuffer.allocate(32 * 1024)
                    while (true) {
                        var filled = 0
                        while (!isComplete(net, filled)) filled += input.read(net, filled, net.size - filled).also { check(it > 0) }
                        wire.limit(filled).position(0)
                        unwrapFrames(client, wire, plain)
                        ackWire.clear().position(4)
                        client.wrap(ByteBuffer.wrap(ack), ackWire)
                        ackWire.putShort(2, (ackWire.position() - 4).toShort())
                        head.getOutputStream().write(ackWire.array(), 0, ackWire.position())
                    }
                }
            }, "floor").apply { isDaemon = true }.start()
            val frames = Frames()
            val wire = ByteBuffer.allocate(512 * 1024)
            val acks = Acks(phone.getInputStream())
            val result = measured("floor") {
                encode(server, frames.next(), wire)
                phone.getOutputStream().write(wire.array(), 0, wire.position())
                acks.await()
            }
            phone.close()
            head.close()
            return result
        }
    }

    /** True if [net] holds a message up to its last AAP frame. */
    private fun isComplete(net: ByteArray, filled: Int): Boolean {
        var at = 0
        while (at + 4 <= filled) {
            val flags = net[at + 1].toInt()
            val length = ((net[at + 2].toInt() and 0xFF) shl 8) or (net[at + 3].toInt() and 0xFF)
            at += length + if (flags and 3 == 1) 8 else 4
            if (flags and 2 != 0) return at <= filled
        }
        return false
    }

    /** Waits for one AAP frame from the head unit. The bench sends nothing else that needs an answer. */
    private class Acks(private val input: InputStream) {
        private val body = ByteArray(64 * 1024)
        fun await() {
            check(input.readNBytes(body, 0, 4) == 4)
            val length = ((body[2].toInt() and 0xFF) shl 8) or (body[3].toInt() and 0xFF)
            check(input.readNBytes(body, 0, length) == length)
        }
    }

    private val constructor = AapSession::class.java.constructors.filter { !it.isSynthetic }.maxBy { it.parameterCount }
    private val hasFlowControl = constructor.parameterCount > 7

    private fun session(certificates: Certificates, flowControl: Boolean): List<Sample> {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { listener ->
            var seq = 0
            var wireBytes = 0L
            val ended = CountDownLatch(1)
            val network = Executors.newSingleThreadExecutor { Thread(it, "network").apply { isDaemon = true } }
            var session: AapSession? = null
            // A session that has a listener for ready wire frames is used that way. An older one gets the step that
            // the app does itself today, so that both end with the same bytes.
            val handler = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(AapSession.Listener::class.java)) { _, method, arguments ->
                when (method.name) {
                    "onWireFrame" -> wireBytes += (arguments[0] as ByteArray).size
                    "onVideo" -> wireBytes += WireFormat.encodeVideoFrame(
                        flags = if (arguments[2] as Boolean) WireFormat.FLAG_VIDEO_KEYFRAME else 0,
                        seq = seq++ and 0xFFFF,
                        timestampUs = arguments[1] as Long,
                        width = 1920,
                        height = 1080,
                        payload = arguments[0] as ByteArray,
                    ).size
                    "onEnded" -> ended.countDown()
                }
                if (flowControl && method.name == "onWireFrame") network.execute { session!!.onVideoDelivered(1) }
                null
            } as AapSession.Listener
            session = if (flowControl) {
                val arguments = arrayOf<Any?>(
                    certificates.identity, AapVideoConfig(), handler, "127.0.0.1", listener.localPort, null, true, true, 8, 1 to 6,
                )
                constructor.newInstance(*arguments.copyOf(constructor.parameterCount)) as AapSession
            } else {
                AapSession(certificates.identity, AapVideoConfig(), handler, port = listener.localPort)
            }
            session.start()
            val socket = listener.accept().apply { tcpNoDelay = true }
            val engine = certificates.phoneTls.createSSLEngine().apply { useClientMode = false }
            val link = AapConnection(engine, socket.getInputStream(), socket.getOutputStream())
            link.receive()
            link.sendPlain(AapId.VERSION_RESPONSE, byteArrayOf(0, 1, 0, 7, 0, 0))
            link.handshake()
            check(link.receive().id == AapId.AUTH_COMPLETE)
            link.send(AapChannel.VIDEO, AapId.MEDIA_START, proto { int(1, 1).int(2, 0) })
            link.send(AapChannel.VIDEO, AapId.MEDIA_CODEC_CONFIG, byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 3, 0, 0, 0, 1, 0x68, 4))
            check(link.receive().id == AapId.MEDIA_ACK)

            val frames = Frames()
            val wire = ByteBuffer.allocate(512 * 1024)
            val acks = Acks(socket.getInputStream())
            val result = measured("tesmaps-aap") {
                encode(engine, frames.next(), wire)
                socket.getOutputStream().write(wire.array(), 0, wire.position())
                acks.await()
            }
            check(wireBytes > 0)
            socket.close()
            ended.await()
            return result
        }
    }

    /** Throwaway keys from the JDK's keytool. */
    private class Certificates(folder: File) {
        val phoneTls: SSLContext
        val identity: HeadUnitIdentity

        init {
            val store = File(folder, "bench.p12")
            val password = "throwaway"
            val tool = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/keytool").path, "-genkeypair", "-alias", "t", "-keyalg", "RSA",
                "-keysize", "2048", "-dname", "CN=bench", "-storetype", "PKCS12", "-keystore", store.path, "-storepass", password,
            ).redirectErrorStream(true).start()
            val output = tool.inputStream.bufferedReader().readText()
            check(tool.waitFor() == 0) { output }
            val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, password.toCharArray()) } }
            fun pem(label: String, der: ByteArray) =
                "-----BEGIN $label-----\n${Base64.getMimeEncoder().encodeToString(der)}\n-----END $label-----\n"
            File(folder, HeadUnitIdentity.CERT_FILE).writeText(pem("CERTIFICATE", keys.getCertificate("t").encoded))
            File(folder, HeadUnitIdentity.KEY_FILE).writeText(pem("PRIVATE KEY", keys.getKey("t", password.toCharArray()).encoded))
            identity = HeadUnitIdentity.load(folder)!!
            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password.toCharArray()) }
            phoneTls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        }

        /** A head unit and a phone that have finished their handshake in memory. */
        fun pair(): Pair<SSLEngine, SSLEngine> {
            val client = identity.engine()
            val server = phoneTls.createSSLEngine().apply { useClientMode = false }
            val toServer = ByteBuffer.allocate(64 * 1024)
            val toClient = ByteBuffer.allocate(64 * 1024)
            val nothing = ByteBuffer.allocate(0)
            val sink = ByteBuffer.allocate(64 * 1024)
            fun step(engine: SSLEngine, from: ByteBuffer, to: ByteBuffer) {
                while (true) {
                    when (engine.handshakeStatus) {
                        HandshakeStatus.NEED_WRAP -> engine.wrap(nothing, to)
                        HandshakeStatus.NEED_TASK -> while (true) (engine.delegatedTask ?: break).run()
                        HandshakeStatus.NEED_UNWRAP, HandshakeStatus.NEED_UNWRAP_AGAIN -> {
                            from.flip()
                            val used = engine.unwrap(from, sink).bytesConsumed()
                            from.compact()
                            if (used == 0) return
                        }
                        else -> return
                    }
                }
            }
            client.beginHandshake()
            server.beginHandshake()
            while (client.handshakeStatus != HandshakeStatus.NOT_HANDSHAKING || server.handshakeStatus != HandshakeStatus.NOT_HANDSHAKING) {
                step(client, toClient, toServer)
                step(server, toServer, toClient)
            }
            return client to server
        }
    }
}
