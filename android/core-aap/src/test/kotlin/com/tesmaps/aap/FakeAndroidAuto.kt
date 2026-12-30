package com.tesmaps.aap

import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import javax.net.ssl.SSLContext
import kotlin.random.Random

/**
 * Android Auto's side of the protocol, with its brake: while [maxUnacked] frames are not acknowledged, it
 * makes no new one. The screen always moves, so a missing frame is always the brake's doing.
 *
 * [waitLimitMs] is what other projects saw on a real phone: after waiting that long, Android Auto sends one frame
 * without a permit. Null means that it waits for ever.
 *
 * `./gradlew :core-aap:fakeAndroidAuto --args="--port 18100"` runs it as a program.
 */
internal class FakeAndroidAuto(
    private val tls: SSLContext,
    port: Int = 0,
    private val waitLimitMs: Long? = null,
    /** Access units to send instead of made-up ones, the first one a keyframe. */
    private val clip: List<ByteArray>? = null,
    private val fps: Int = 60,
) : AutoCloseable {
    /** A frame that was sent. [index] counts all frames; a delta frame needs the one before it. [tick] counts
     *  the refreshes of the display. */
    class Made(val index: Int, val tick: Int, val atNs: Long, val isKeyframe: Boolean, val hadPermit: Boolean)

    private val server = ServerSocket(port, 1, InetAddress.getLoopbackAddress())
    val port: Int get() = server.localPort

    val made = ConcurrentLinkedQueue<Made>()
    val touchedAt = ConcurrentLinkedQueue<Long>()
    val streams = AtomicInteger()
    val acks = AtomicInteger()
    @Volatile var maxUnacked = 0
        private set
    /** The most frames that were on their way at one time, with and without a permit. */
    @Volatile var mostUnacked = 0
        private set
    val permitsNow: Int get() = synchronized(lock) { permits }

    /** False stops the picture, as on a parked car. */
    @Volatile var moving = true

    private val lock = Any()
    private var permits = 0 // Guarded by lock, as the next two.
    private var unacked = 0
    private var streaming = false
    @Volatile private var running = true

    init {
        Thread(::serve, "fake-aa").apply { isDaemon = true }.start()
    }

    override fun close() {
        running = false
        server.close()
    }

    private fun serve() {
        while (running) {
            try {
                server.accept().use { socket ->
                    socket.tcpNoDelay = true
                    talk(AapConnection(tls.createSSLEngine().apply { useClientMode = false }, socket.getInputStream(), socket.getOutputStream()))
                }
            } catch (t: java.io.IOException) {
                if (running) println("fake android auto: ${t.message ?: t.javaClass.simpleName}")
            }
            synchronized(lock) { streaming = false }
        }
    }

    private fun talk(link: AapConnection) {
        check(link.receive().id == AapId.VERSION_REQUEST)
        link.sendPlain(AapId.VERSION_RESPONSE, byteArrayOf(0, 1, 0, 7, 0, 0))
        link.handshake()
        check(link.receive().id == AapId.AUTH_COMPLETE)
        link.send(0, AapId.SERVICE_DISCOVERY_REQUEST, proto { string(4, "fake phone") })
        link.send(AapChannel.VIDEO, AapId.CHANNEL_OPEN_REQUEST, proto { int(1, 0).int(2, AapChannel.VIDEO) }, control = true)
        link.send(AapChannel.VIDEO, AapId.MEDIA_SETUP, proto { int(1, 3) })
        val encoder = Thread({ runCatching { encode(link) } }, "fake-aa-encoder").apply { isDaemon = true }
        encoder.start()
        try {
            while (true) if (!answer(link, link.receive())) return
        } finally {
            encoder.interrupt()
            encoder.join()
        }
    }

    /** Returns false at the end of the session. */
    private fun answer(link: AapConnection, message: AapMessage): Boolean {
        when {
            message.channel == AapChannel.VIDEO && message.id == AapId.MEDIA_CONFIG ->
                maxUnacked = ProtoMessage.parse(message.body).int(2)!!
            message.channel == AapChannel.VIDEO && message.id == AapId.MEDIA_ACK -> {
                val ack = ProtoMessage.parse(message.body)
                acks.incrementAndGet()
                synchronized(lock) {
                    if (ack.int(1) == streams.get()) {
                        permits += ack.int(2)!!
                        unacked--
                    }
                }
            }
            message.channel == AapChannel.VIDEO && message.id == AapId.VIDEO_FOCUS_NOTIFICATION -> {
                val projected = ProtoMessage.parse(message.body).int(1) == 1
                if (projected) startStream(link) else stopStream(link)
            }
            message.channel == AapChannel.INPUT && message.id == AapId.INPUT_REPORT -> touchedAt.add(System.nanoTime())
            message.channel == 0 && message.id == AapId.BYEBYE_REQUEST -> {
                link.send(0, AapId.BYEBYE_RESPONSE, ByteArray(0))
                return false
            }
        }
        return true
    }

    private fun startStream(link: AapConnection) = synchronized(lock) {
        if (streaming) return
        link.send(AapChannel.VIDEO, AapId.MEDIA_START, proto { int(1, streams.incrementAndGet()).int(2, 0) })
        if (clip == null) link.send(AapChannel.VIDEO, AapId.MEDIA_CODEC_CONFIG, CODEC_CONFIG)
        permits = maxUnacked
        unacked = 0
        streaming = true
    }

    private fun stopStream(link: AapConnection) = synchronized(lock) {
        if (!streaming) return
        streaming = false
        link.send(AapChannel.VIDEO, AapId.MEDIA_STOP, ByteArray(0))
    }

    private fun encode(link: AapConnection) {
        val start = System.nanoTime()
        var ticks = 0
        var stream = 0
        var inStream = 0
        var waitingSince = 0L
        while (!Thread.interrupted()) {
            val tick = start + ++ticks * 1_000_000_000L / fps
            while (System.nanoTime() < tick) LockSupport.parkNanos(tick - System.nanoTime())
            if (!moving) continue
            synchronized(lock) {
                if (!streaming) return@synchronized
                val hasPermit = permits > 0
                if (!hasPermit) {
                    if (waitingSince == 0L) waitingSince = tick
                    if (waitLimitMs == null || tick - waitingSince < waitLimitMs * 1_000_000) return@synchronized
                }
                waitingSince = 0
                if (hasPermit) permits--
                mostUnacked = maxOf(mostUnacked, ++unacked)
                if (stream != streams.get()) {
                    stream = streams.get()
                    inStream = 0
                }
                val frame = Made(made.size, ticks, tick, inStream == 0, hasPermit)
                made.add(frame)
                link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, message(frame, inStream++))
            }
        }
    }

    private fun message(frame: Made, inStream: Int): ByteArray {
        val timestamp = ByteBuffer.allocate(8).putLong(frame.atNs / 1_000).array()
        if (clip != null) return timestamp + clip[inStream % clip.size]
        val size = if (frame.isKeyframe) 120_000 else Random.nextInt(11_000, 22_000)
        val picture = ByteArray(size) { 0x55 }
        ByteBuffer.wrap(picture).putInt(1).put(if (frame.isKeyframe) 0x65 else 0x41).putInt(frame.index)
        return timestamp + picture
    }

    companion object {
        val CODEC_CONFIG = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 3, 0, 0, 0, 1, 0x68, 4)

        /** The [Made.index] in the picture of a frame that this class made up. */
        fun indexOf(annexB: ByteArray, isKeyframe: Boolean): Int =
            ByteBuffer.wrap(annexB).getInt(5 + if (isKeyframe) CODEC_CONFIG.size else 0)

        /** A clip of tools/desktop-runner: keyframe flag u8, size u32 BE, access unit. */
        private fun readClip(file: File): List<ByteArray> = DataInputStream(file.inputStream().buffered()).use { input ->
            buildList {
                while (true) {
                    if (input.read() < 0) break
                    add(ByteArray(input.readInt()).also(input::readFully))
                }
            }
        }

        @JvmStatic
        fun main(args: Array<String>) {
            fun option(name: String) = args.indexOf(name).takeIf { it >= 0 }?.let { args[it + 1] }
            // The head unit needs some identity too. It is written here if the folder is given and has none.
            val folder = option("--identity")?.let { File(it).apply { mkdirs() } }
            val temporary = Files.createTempDirectory("fake-aa").toFile()
            val certificates = TestCertificates(folder?.takeIf { it.list().isNullOrEmpty() } ?: temporary)
            Runtime.getRuntime().addShutdownHook(Thread { temporary.deleteRecursively() })
            val fake = FakeAndroidAuto(
                certificates.phoneTls,
                port = option("--port")?.toInt() ?: 18100,
                waitLimitMs = option("--wait-limit-ms")?.toLong(),
                clip = option("--clip")?.let { readClip(File(it)) },
            )
            println("fake Android Auto on 127.0.0.1:${fake.port}")
            var before = 0
            while (true) {
                Thread.sleep(5_000)
                val frames = fake.made.size
                println("%.1f fps, window %d, %d streams, most unacked %d, %d without a permit".format(
                    (frames - before) / 5.0, fake.maxUnacked, fake.streams.get(), fake.mostUnacked, fake.made.count { !it.hadPermit },
                ))
                before = frames
            }
        }
    }
}
