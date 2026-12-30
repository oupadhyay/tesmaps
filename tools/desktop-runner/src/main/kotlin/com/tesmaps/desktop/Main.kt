package com.tesmaps.desktop

import com.tesmaps.aap.AapSession
import com.tesmaps.aap.AapVideoConfig
import com.tesmaps.aap.HeadUnitIdentity
import com.tesmaps.net.ClientCallback
import com.tesmaps.net.LocalWebServer
import com.tesmaps.net.TlsIdentity
import com.tesmaps.net.TransportMode
import com.tesmaps.net.WebSocketHub
import com.tesmaps.net.WireFormat
import java.io.DataInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.system.exitProcess

private const val USAGE = """
Shows Android Auto (or a recorded clip) in a desktop browser, through the same code as the phone app.

  adb forward tcp:5277 tcp:5277
  desktop-runner --android-auto 5277
  desktop-runner --clip <file>          repeated [keyframe u8][length u32 BE][Annex-B] records at 60 fps

  --identity <folder>  headunit.crt and headunit.key (default ~/.tesmaps/headunit, see tools/fetch-aa-identity.ps1)
  --web <folder>   built web client (default web/dist)
  --port <n>       page port (default 8443)
  --tls <folder>   serve HTTPS with fullchain.pem and privkey.pem instead of http://localhost
  --720            ask Android Auto for 720p instead of 1080p
  --dpi <n>        Android Auto interface density (default: fits the shape)
  --view <w>x<h>   shape of the picture, as the phone gets it from the page (default 16:9)
"""

private interface Source {
    fun requestKeyframe()
    fun touch(event: WireFormat.TouchEvent) = Unit
    fun stop() = Unit
}

fun main(args: Array<String>) {
    fun option(name: String): String? = args.indexOf(name).takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
    val androidAuto = option("--android-auto")
    val clip = option("--clip")
    if ((androidAuto == null) == (clip == null)) {
        println(USAGE)
        exitProcess(2)
    }
    val web = File(option("--web") ?: "web/dist")
    check(File(web, "index.html").isFile) { "$web has no web client. Run the web build first" }
    val port = option("--port")?.toInt() ?: 8443
    val tls = option("--tls")?.let { checkNotNull(TlsIdentity.load(File(it))) { "no certificate in $it" } }
    val lines = if ("--720" in args || clip != null) 720 else 1080
    val view = option("--view")?.split('x')?.map(String::toInt) ?: listOf(16, 9)
    val config = AapVideoConfig.fit(lines, 60, view[0], view[1]).let { fit -> option("--dpi")?.let { fit.copy(density = it.toInt()) } ?: fit }

    val secret = "TESMAPS1"
    val sequence = AtomicInteger()
    val sent = AtomicInteger()
    val dropped = AtomicInteger()
    val done = CountDownLatch(1)
    lateinit var source: Source

    lateinit var hub: WebSocketHub
    hub = WebSocketHub(
        object : ClientCallback {
            override fun onClientConnected(remoteAddr: String) {
                println("browser connected: $remoteAddr")
                source.requestKeyframe()
            }

            override fun onClientDisconnected(reason: String) = println("browser disconnected: $reason")

            override fun onControlMessage(jsonUtf8: ByteArray) {
                when (val message = WireFormat.decodeControlMessage(jsonUtf8)) {
                    is WireFormat.ControlMessage.Ping -> hub.sendControl(
                        WireFormat.encodeControlMessage(
                            WireFormat.ControlMessage.Pong(message.ts, System.currentTimeMillis(), message.seq),
                        ),
                    )
                    is WireFormat.ControlMessage.IdrRequest -> source.requestKeyframe()
                    is WireFormat.ControlMessage.Telemetry -> message.payload["mark"]?.let { println("mark $it") }
                    is WireFormat.ControlMessage.Config, is WireFormat.ControlMessage.SmokeCmd -> println("page: ${jsonUtf8.decodeToString()}")
                    else -> Unit
                }
            }

            override fun onTouchEvent(touchBytes: ByteArray) = source.touch(WireFormat.decodeTouchEvent(touchBytes))
        },
        log = ::println,
    ) { WebSocketHub.authToken(secret) }

    fun send(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) {
        val frame = WireFormat.encodeVideoFrame(
            flags = if (isKeyframe) WireFormat.FLAG_VIDEO_KEYFRAME else 0,
            seq = sequence.getAndIncrement() and 0xFFFF,
            timestampUs = timestampUs,
            width = config.width,
            height = config.height,
            payload = annexB,
        )
        if (hub.sendVideo(frame, isKeyframe)) sent.incrementAndGet() else dropped.incrementAndGet()
    }

    source = if (clip != null) {
        ClipSource(File(clip), ::send)
    } else {
        val identityDir = File(option("--identity") ?: "${System.getProperty("user.home")}/.tesmaps/headunit")
        val identity = checkNotNull(HeadUnitIdentity.load(identityDir)) { "no headunit.crt and headunit.key in $identityDir" }
        AndroidAutoSource(
            identity,
            config,
            androidAuto!!.toInt(),
            ::send,
            done::countDown,
        )
    }

    val server = LocalWebServer(log = {}, webSockets = hub) { path ->
        if (path == TransportMode.CONFIG_PATH) {
            TransportMode.WEBSOCKET.configJson(TransportMode.pageBuild(File(web, "index.html").readText()))
        } else {
            File(web, path).takeIf { it.isFile }?.readBytes()
        }
    }
    server.start(tls, "127.0.0.1", port)
    println("open ${if (tls == null) "http://localhost" else "https://${tls.hostName}"}:$port/#code=$secret")

    // Say goodbye on Ctrl+C, or Android Auto's server stops accepting connections.
    Runtime.getRuntime().addShutdownHook(Thread {
        source.stop()
        done.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS)
    })
    println("type q and Enter to stop, or a JSON message for the page, such as {\"type\":\"phone_status\",\"thermal\":1}")
    Thread {
        while (true) {
            val line = (readlnOrNull() ?: break).trim()
            if (line == "q") exitProcess(0)
            if (line.startsWith("{")) hub.sendControl(line.toByteArray())
        }
    }.apply { isDaemon = true }.start()
    while (done.count > 0) {
        if (done.await(5, java.util.concurrent.TimeUnit.SECONDS)) break
        println("video: ${sent.getAndSet(0) / 5.0} fps sent, ${dropped.getAndSet(0)} not sent")
    }
    server.stop()
    exitProcess(0)
}

private class AndroidAutoSource(
    identity: HeadUnitIdentity,
    config: AapVideoConfig,
    port: Int,
    send: (ByteArray, Long, Boolean) -> Unit,
    onEnded: () -> Unit,
) : Source {
    private val session = AapSession(
        identity,
        config,
        object : AapSession.Listener {
            override fun onStatus(message: String) = println("android auto: $message")
            override fun onVideo(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) = send(annexB, timestampUs, isKeyframe)
            override fun onEnded(reason: String, byUser: Boolean) {
                println("android auto ended: $reason")
                onEnded()
            }
        },
        port = port,
    ).also { it.start() }

    override fun requestKeyframe() = session.requestKeyframe()
    override fun touch(event: WireFormat.TouchEvent) = session.sendTouch(event)
    override fun stop() = session.stop()
}

private class ClipSource(file: File, private val send: (ByteArray, Long, Boolean) -> Unit) : Source {
    private class Frame(val isKeyframe: Boolean, val data: ByteArray)

    private val frames = DataInputStream(file.inputStream().buffered()).use { input ->
        buildList {
            while (true) {
                val key = input.read()
                if (key < 0) break
                add(Frame(key == 1, ByteArray(input.readInt()).also(input::readFully)))
            }
        }
    }

    @Volatile private var restart = false

    init {
        Thread({
            val start = System.nanoTime()
            var tick = 0L
            var next = 0
            while (true) {
                if (restart) {
                    restart = false
                    next = 0
                }
                val frame = frames[next]
                next = (next + 1) % frames.size
                send(frame.data, tick * 16_667, frame.isKeyframe)
                tick++
                val sleepNs = start + tick * 16_666_667 - System.nanoTime()
                if (sleepNs > 0) Thread.sleep(sleepNs / 1_000_000, (sleepNs % 1_000_000).toInt())
            }
        }, "clip").apply { isDaemon = true }.start()
    }

    override fun requestKeyframe() {
        restart = true
    }

    override fun touch(event: WireFormat.TouchEvent) =
        println("touch ${event.actionLabel} ${event.pointers.joinToString { "%.3f,%.3f".format(it.xFloat, it.yFloat) }}")
}
