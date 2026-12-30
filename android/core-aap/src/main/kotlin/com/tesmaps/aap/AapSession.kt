package com.tesmaps.aap

import com.tesmaps.net.AnnexBHelper
import com.tesmaps.net.WireFormat
import java.io.Closeable
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Head unit side of one Android Auto session, against Android Auto's own developer "head unit server".
 *
 * That server serves one connection at a time and can stop answering if a connection dies without a goodbye,
 * so never probe the port, and always end a session with [stop].
 *
 * Protocol references (GPL-3.0): opencardev/aasdk, YegorkaPomidorka/headswap, MohammedEl-sayedAhmed/Hopscreen.
 */
class AapSession(
    private val identity: HeadUnitIdentity,
    private val video: AapVideoConfig,
    private val listener: Listener,
    private val host: String = "127.0.0.1",
    private val port: Int = 5277,
    /** Without one, Android Auto's requests to open the microphone are refused. */
    private val microphone: AapMicrophone? = null,
    nightMode: Boolean = true,
    /** Acknowledge a video frame only after [onVideoDelivered], so that Android Auto pauses while the link is down. */
    private val flowControl: Boolean = false,
    /** Frames that Android Auto may send ahead of their acknowledgements. */
    private val videoWindow: Int = if (flowControl) FLOW_CONTROL_WINDOW else VIDEO_WINDOW,
    /** Major and minor protocol version to ask for. */
    private val protocolVersion: Pair<Int, Int> = 1 to 6,
    private val readHook: ((Socket) -> ReadHook)? = null,
) {
    /**
     * Lets the app do to the socket what plain Java cannot. Closed together with the socket, and possibly more than
     * once.
     */
    interface ReadHook : Closeable {
        /** Called on the session thread after each read that brought data. Must not fail. */
        fun afterRead()
    }

    /** Called on the session thread, except for [onStatus] about voice input. */
    interface Listener {
        fun onStatus(message: String)

        /**
         * One video frame, ready to send: the [WireFormat] header, then the picture. Only the sequence number is
         * missing, see [WireFormat.setVideoSeq]. The array belongs to the listener. Overriding this instead of
         * [onVideo] saves a copy of each frame.
         */
        fun onWireFrame(frame: ByteArray, timestampUs: Long, isKeyframe: Boolean) =
            onVideo(frame.copyOfRange(WireFormat.VIDEO_HEADER_SIZE, frame.size), timestampUs, isKeyframe)

        /** One Annex-B access unit. A keyframe always starts with SPS and PPS. */
        fun onVideo(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) {}

        /** Called on the send thread with the time since [sendTouch]. */
        fun onTouchSent(delayMs: Double) {}

        /** The last call of a session. [byUser] means that Android Auto was closed on purpose, not that it failed. */
        fun onEnded(reason: String, byUser: Boolean)
    }

    private val sender = Executors.newSingleThreadScheduledExecutor { 
        Thread(it, "tesmaps-aap-send").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY // It carries the touches, and the acknowledgements that keep the video going.
        }
    }
    /** Opening and closing a recorder can take hundreds of ms, which would hold up the video on the session thread. */
    private val microphoneRunner = Executors.newSingleThreadExecutor { Thread(it, "tesmaps-aap-mic").apply { isDaemon = true } }

    @Volatile private var sessionThread: Thread? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var openHook: ReadHook? = null
    @Volatile private var connection: AapConnection? = null
    @Volatile private var stopReason: String? = null
    @Volatile private var closedByUser = false
    @Volatile private var ignoreNativeRequestsUntil = 0L
    private var lastFocusCycleMs = Long.MIN_VALUE / 2 // Guarded by this.
    @Volatile private var awaitingKeyframe = false
    @Volatile private var night = nightMode
    @Volatile private var nightSensorOpen = false
    private var codecConfig = ByteArray(0)
    private var videoSeen = false
    private val videoAcks = VideoAcks(videoWindow, flowControl, video.fps)
    private val ackLock = Any()
    private var videoAck = mediaAck(0) // Guarded by ackLock.
    private var ackTimerAt = Long.MAX_VALUE // Guarded by ackLock.
    private val ackQueued = AtomicBoolean()
    private var audioAck = mediaAck(0)
    private val microphoneLock = Any()
    /** Counts up for each voice input. Used only on [microphoneRunner]. */
    private var microphoneSession = 0
    @Volatile private var openMicrophoneSession = 0 // 0 = closed
    private val queuedMicrophoneFrames = AtomicInteger()

    fun start() {
        // This thread carries the video, so it goes before other work. Android maps this to "urgent display".
        sessionThread = Thread(::run, "tesmaps-aap").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /** Says goodbye first, so that the head unit server accepts the next connection. */
    fun stop(reason: String = "stopped") {
        if (stopReason != null) return
        stopReason = reason
        val live = connection
        runCatching {
            if (live != null) sender.execute { runCatching { live.send(0, AapId.BYEBYE_REQUEST, proto { int(1, 1) }) } }
            // The phone's answer normally ends the read loop before this.
            sender.schedule({ closeSocket() }, if (live != null) GOODBYE_TIMEOUT_MS else 0, TimeUnit.MILLISECONDS)
        }
    }

    /** Coordinates are 0..65535 across the picture, as the browser sends them. */
    fun sendTouch(event: WireFormat.TouchEvent) {
        val action = when (event.action) {
            WireFormat.TOUCH_ACTION_DOWN -> 0
            WireFormat.TOUCH_ACTION_UP, WireFormat.TOUCH_ACTION_CANCEL -> 1
            WireFormat.TOUCH_ACTION_MOVE -> 2
            WireFormat.TOUCH_ACTION_POINTER_DOWN -> 5
            WireFormat.TOUCH_ACTION_POINTER_UP -> 6
            else -> return
        }
        val timestampNs = System.nanoTime()
        val report = proto {
            int(1, timestampNs)
            message(3) {
                for (pointer in event.pointers) {
                    message(1) {
                        int(1, scale(pointer.xNorm, video.width))
                        int(2, scale(pointer.yNorm, video.height))
                        int(3, pointer.pointerId)
                    }
                }
                int(2, event.actionIndex)
                int(3, action)
            }
        }
        runLater {
            it.send(AapChannel.INPUT, AapId.INPUT_REPORT, report)
            listener.onTouchSent((System.nanoTime() - timestampNs) / 1_000_000.0)
        }
    }

    /** Switches Android Auto between its dark and its light look. */
    fun setNightMode(value: Boolean) {
        if (night == value) return
        night = value
        // Before that, the answer to Android Auto's sensor request carries the value.
        if (nightSensorOpen) runLater { it.send(AapChannel.SENSOR, AapId.SENSOR_BATCH, nightReport()) }
    }

    /**
     * [frames] frames given to [Listener.onVideo] left the phone, or never will. With flow control, Android Auto gets
     * its acknowledgement only now, so it makes no frames that the link cannot carry. Never blocks, and may be called
     * from any thread, also from inside the listener.
     */
    fun onVideoDelivered(frames: Int) {
        if (!flowControl) return
        videoAcks.onDelivered(frames, System.nanoTime())
        sendAcksSoon()
    }

    /** The client is gone, or a new one came: no reports will follow for the frames so far. Never blocks. */
    fun releaseVideo() {
        if (!flowControl) return
        videoAcks.releaseAll()
        sendAcksSoon()
    }

    /** Paces the acknowledgements, so that Android Auto makes at most [fps] frames per second. Needs no restart. */
    fun setMaxFps(fps: Int) {
        videoAcks.setMaxFps(if (fps < video.fps) fps else 0)
        sendAcksSoon()
    }

    /**
     * AAP has no keyframe request, and Android Auto sends keyframes only every 35-55 s. Giving the screen back and
     * taking it again restarts the video stream, which begins with a keyframe after about half a second.
     */
    fun requestKeyframe() {
        if (!videoSeen) return
        val now = nowMs()
        synchronized(this) {
            // A page that joins just after another one needs its own keyframe, so wait long only for a missing answer.
            val interval = if (awaitingKeyframe) KEYFRAME_TIMEOUT_MS else FOCUS_CYCLE_INTERVAL_MS
            if (now - lastFocusCycleMs < interval) return
            lastFocusCycleMs = now
            awaitingKeyframe = true
        }
        ignoreNativeRequestsUntil = now + FOCUS_CYCLE_GAP_MS + 2_000
        sendLater(AapChannel.VIDEO, AapId.VIDEO_FOCUS_NOTIFICATION) { int(1, 2).bool(2, false) }
        sendLater(AapChannel.VIDEO, AapId.VIDEO_FOCUS_NOTIFICATION, FOCUS_CYCLE_GAP_MS) { int(1, 1).bool(2, true) }
    }

    private fun scale(norm: Int, size: Int): Int = (norm.coerceIn(0, 65535).toLong() * (size - 1) / 65535).toInt()
    private fun nowMs() = System.nanoTime() / 1_000_000

    private fun sendLater(channel: Int, id: Int, delayMs: Long = 0, build: ProtoWriter.() -> Unit) =
        runLater(delayMs) { it.send(channel, id, proto(build)) }

    /** Tasks without a delay run in the order of the calls. */
    private fun runLater(delay: Long = 0, unit: TimeUnit = TimeUnit.MILLISECONDS, send: (AapConnection) -> Unit) {
        val live = connection ?: return
        try {
            sender.schedule({ runCatching { send(live) } }, delay, unit)
        } catch (_: RejectedExecutionException) {
            // The session just ended.
        }
    }

    private fun sendAcksSoon() {
        // On the session thread this comes from inside the listener, and [onVideoFrame] sends them right after it.
        if (Thread.currentThread() === sessionThread) return
        if (connection == null || !ackQueued.compareAndSet(false, true)) return
        runLater {
            ackQueued.set(false)
            sendDueAcks(it)
        }
    }

    /** Sends the video acknowledgements that are due, and comes back when the next one is. */
    private fun sendDueAcks(live: AapConnection): Unit = synchronized(ackLock) {
        val now = System.nanoTime()
        repeat(videoAcks.take(now)) { live.send(AapChannel.VIDEO, videoAck) }
        val next = videoAcks.nextTakeAt()
        if (next < ackTimerAt) {
            ackTimerAt = next
            runLater(next - now, TimeUnit.NANOSECONDS) {
                synchronized(ackLock) { if (ackTimerAt == next) ackTimerAt = Long.MAX_VALUE }
                sendDueAcks(it)
            }
        }
    }

    private fun closeSocket() {
        // It may hold the connection open, and Android Auto has to learn that this one is over.
        runCatching { openHook?.close() }
        runCatching { socket?.close() }
    }

    private fun run() {
        var reason: String
        try {
            reason = serve()
        } catch (t: Throwable) {
            reason = t.message ?: t.javaClass.simpleName
        }
        connection = null
        closeSocket()
        sender.shutdownNow()
        microphoneRunner.execute { closeMicrophone("the session ended") }
        microphoneRunner.shutdown()
        microphoneRunner.awaitTermination(MICROPHONE_CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        listener.onEnded(stopReason ?: reason, closedByUser)
    }

    private fun serve(): String {
        val tcp = Socket().also { socket = it }
        tcp.tcpNoDelay = true
        listener.onStatus("Connecting to Android Auto")
        try {
            tcp.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        } catch (t: java.io.IOException) {
            return "Android Auto's head unit server is not running (${t.message})"
        }
        tcp.soTimeout = READ_TIMEOUT_MS

        val hook = readHook?.invoke(tcp).also { openHook = it }
        if (stopReason != null) return "stopped" // Its closing may have come before the hook.
        val live = AapConnection(identity.engine(), tcp.getInputStream(), tcp.getOutputStream()) { hook?.afterRead() }
        live.sendPlain(AapId.VERSION_REQUEST, AapConnection.u16(protocolVersion.first) + AapConnection.u16(protocolVersion.second))
        val version = try {
            live.receive()
        } catch (_: java.net.SocketTimeoutException) {
            return "Android Auto does not answer. Stop and start its head unit server"
        } catch (_: java.io.EOFException) {
            // `adb forward` accepts the connection even when nothing listens on the phone.
            return "Android Auto's head unit server closed the connection. Is it running?"
        }
        if (version.id != AapId.VERSION_RESPONSE || version.body.size < 6) return "unexpected reply ${version.id} to the version request"
        fun u16(at: Int) = ((version.body[at].toInt() and 0xFF) shl 8) or (version.body[at + 1].toInt() and 0xFF)
        if (u16(4) != 0) return "Android Auto refused protocol ${protocolVersion.first}.${protocolVersion.second} (status ${u16(4)})"
        listener.onStatus("Android Auto protocol ${u16(0)}.${u16(2)}")

        live.handshake()
        live.sendPlain(AapId.AUTH_COMPLETE, proto { int(1, 0) })
        listener.onStatus("Secure link ready")
        connection = live

        while (true) {
            val message = live.receive()
            val end = if (message.id == AapId.CHANNEL_OPEN_REQUEST && message.channel != 0) {
                live.send(message.channel, AapId.CHANNEL_OPEN_RESPONSE, proto { int(1, 0) }, control = true)
                null
            } else {
                when (message.channel) {
                    AapConnection.CONTROL_CHANNEL -> onControl(live, message)
                    AapChannel.VIDEO, AapChannel.SYSTEM_AUDIO -> onMedia(live, message)
                    AapChannel.MICROPHONE -> onMicrophone(live, message)
                    AapChannel.SENSOR -> onSensor(live, message)
                    AapChannel.INPUT -> onInput(live, message)
                    else -> null
                }
            }
            if (end != null) return end
        }
    }

    /** Returns the reason if the session is over. */
    private fun onControl(live: AapConnection, message: AapMessage): String? {
        val body = message.body
        when (message.id) {
            AapId.SERVICE_DISCOVERY_REQUEST -> {
                listener.onStatus("Android Auto is starting")
                live.send(0, AapId.SERVICE_DISCOVERY_RESPONSE, serviceDiscoveryResponse(video))
            }
            AapId.PING_REQUEST ->
                live.send(0, AapId.PING_RESPONSE, proto { int(1, ProtoMessage.parse(body).long(1) ?: 0L) })
            AapId.NAV_FOCUS_REQUEST -> live.send(0, AapId.NAV_FOCUS_NOTIFICATION, proto { int(1, 2) })
            AapId.AUDIO_FOCUS_REQUEST -> {
                val state = when (ProtoMessage.parse(body).int(1)) {
                    2 -> 2 // transient
                    3 -> 7 // transient, guidance only
                    4 -> 3 // release: loss
                    else -> 1
                }
                live.send(0, AapId.AUDIO_FOCUS_NOTIFICATION, proto { int(1, state) })
            }
            AapId.BYEBYE_REQUEST -> {
                live.send(0, AapId.BYEBYE_RESPONSE, ByteArray(0))
                closedByUser = true
                return "Android Auto ended the session"
            }
            AapId.BYEBYE_RESPONSE -> return "stopped"
        }
        return null
    }

    private fun onMedia(live: AapConnection, message: AapMessage): String? {
        val isVideo = message.channel == AapChannel.VIDEO
        when (message.id) {
            AapId.MEDIA_SETUP -> {
                live.send(message.channel, AapId.MEDIA_CONFIG, proto {
                    int(1, 2) // ready
                    int(2, if (isVideo) videoWindow else AUDIO_WINDOW)
                    int(3, 0)
                })
                if (isVideo) live.send(message.channel, AapId.VIDEO_FOCUS_NOTIFICATION, proto { int(1, 1).bool(2, true) })
            }
            AapId.MEDIA_START -> {
                val ack = mediaAck(ProtoMessage.parse(message.body).int(1) ?: 0)
                if (isVideo) endVideoStream(live, ack) else audioAck = ack
            }
            AapId.MEDIA_STOP -> if (isVideo) endVideoStream(live)
            AapId.MEDIA_CODEC_CONFIG -> {
                if (isVideo) codecConfig = message.body
                live.send(message.channel, if (isVideo) synchronized(ackLock) { videoAck } else audioAck)
            }
            AapId.MEDIA_DATA -> if (isVideo) onVideoFrame(live, message.data) else live.send(message.channel, audioAck)
            AapId.VIDEO_FOCUS_REQUEST -> {
                val request = ProtoMessage.parse(message.body)
                val userLeft = request.int(2) == 2 && request.int(3) != 1 // native screen, not "phone screen off"
                // The phone also sends this at startup and in answer to our own focus cycle.
                if (userLeft && videoSeen && nowMs() > ignoreNativeRequestsUntil) {
                    closedByUser = true
                    stop("closed from the Android Auto screen")
                } else {
                    live.send(message.channel, AapId.VIDEO_FOCUS_NOTIFICATION, proto { int(1, 1).bool(2, false) })
                }
            }
        }
        return null
    }

    /**
     * Turns the message into a wire frame in place: the wire header covers the id and the timestamp, and
     * [AapMessage.HEADROOM] puts the picture right behind it.
     */
    private fun onVideoFrame(live: AapConnection, message: ByteArray) {
        val hasPicture = message.size > WireFormat.VIDEO_HEADER_SIZE
        var timestampUs = 0L
        if (hasPicture) for (i in AapMessage.PAYLOAD until WireFormat.VIDEO_HEADER_SIZE) timestampUs = (timestampUs shl 8) or (message[i].toLong() and 0xFF)
        // The listener may report the frame from inside its call, so it has to count before that.
        val afterHold = videoAcks.onFrame(System.nanoTime(), timestampUs * 1_000)
        if (hasPicture) {
            val types = AnnexBHelper.leadingNaluTypes(message, WireFormat.VIDEO_HEADER_SIZE)
            val isKeyframe = AnnexBHelper.hasNaluType(types, AnnexBHelper.NALU_TYPE_IDR)
            if (isKeyframe) awaitingKeyframe = false
            if (!videoSeen) {
                videoSeen = true
                listener.onStatus("Android Auto is on screen")
            }
            // The phone sends SPS and PPS once per stream; a browser that joins later needs them again.
            val needsConfig = isKeyframe && !AnnexBHelper.hasNaluType(types, AnnexBHelper.NALU_TYPE_SPS)
            val frame = if (needsConfig) withCodecConfig(message) else message
            val flags = (if (isKeyframe) WireFormat.FLAG_VIDEO_KEYFRAME else 0) or (if (afterHold) WireFormat.FLAG_VIDEO_AFTER_HOLD else 0)
            WireFormat.writeVideoHeader(frame, flags, 0, timestampUs, video.width, video.height)
            listener.onWireFrame(frame, timestampUs, isKeyframe)
        } else {
            onVideoDelivered(1) // Nothing to show.
        }
        sendDueAcks(live)
    }

    private fun withCodecConfig(message: ByteArray): ByteArray {
        val pictureAt = WireFormat.VIDEO_HEADER_SIZE
        val frame = ByteArray(message.size + codecConfig.size)
        codecConfig.copyInto(frame, pictureAt)
        message.copyInto(frame, pictureAt + codecConfig.size, pictureAt)
        return frame
    }

    /**
     * Android Auto starts each stream with a full window. So the frames of the old one are acknowledged now, under
     * their own session id, and count no more.
     */
    private fun endVideoStream(live: AapConnection, nextAck: ByteArray? = null) = synchronized(ackLock) {
        repeat(videoAcks.reset(System.nanoTime())) { live.send(AapChannel.VIDEO, videoAck) }
        if (nextAck != null) videoAck = nextAck
    }

    private fun onMicrophone(live: AapConnection, message: AapMessage): String? {
        when (message.id) {
            AapId.MEDIA_SETUP -> live.send(message.channel, AapId.MEDIA_CONFIG, proto { int(1, 2).int(2, 1).int(3, 0) })
            AapId.MICROPHONE_REQUEST -> {
                val open = ProtoMessage.parse(message.body).int(1) == 1
                microphoneRunner.execute {
                    if (open) openMicrophone() else {
                        closeMicrophone("Android Auto closed it")
                        respondToMicrophoneRequest(STATUS_OK)
                    }
                }
            }
            // Acknowledgements need no action: [sendMicrophoneFrame] limits the queue by itself.
        }
        return null
    }

    private fun openMicrophone() {
        closeMicrophone("Android Auto opened it again") // It may do that without closing it first.
        val session = ++microphoneSession
        // The lock holds back the first audio until the answer is in the queue.
        val opened = synchronized(microphoneLock) {
            val framer = MicrophoneFramer { sendMicrophoneFrame(session, it) }
            var recorded = 0L
            val started = microphone?.start { pcm ->
                val before = recorded
                recorded += pcm.size
                if (recorded >= MICROPHONE_LIMIT_BYTES && before < MICROPHONE_LIMIT_BYTES) closeMicrophoneAtLimit(session)
                synchronized(microphoneLock) { framer.add(pcm) }
            } == true
            if (started) openMicrophoneSession = session
            respondToMicrophoneRequest(if (started) STATUS_OK else STATUS_INTERNAL_ERROR)
            started
        }
        listener.onStatus(if (opened) "Voice input started" else "Voice input is not available")
    }

    private fun closeMicrophone(reason: String) {
        if (openMicrophoneSession == 0) return
        openMicrophoneSession = 0
        microphone?.stop(reason)
    }

    /**
     * Android Auto once left the microphone open for 47 minutes. AAP has no message with which a head unit ends a
     * voice input, so this only stops the recording: Android Auto hears nothing more until it asks again.
     */
    private fun closeMicrophoneAtLimit(session: Int) {
        try {
            microphoneRunner.execute {
                if (openMicrophoneSession == session) closeMicrophone("time limit of $MICROPHONE_LIMIT_SECONDS s")
            }
        } catch (_: RejectedExecutionException) {
            // The session just ended, which also closes the microphone.
        }
    }

    private fun respondToMicrophoneRequest(status: Long) {
        val session = microphoneSession
        sendLater(AapChannel.MICROPHONE, AapId.MICROPHONE_RESPONSE) { int(1, status).int(2, session) }
    }

    private fun sendMicrophoneFrame(session: Int, pcm: ByteArray) {
        if (openMicrophoneSession != session) return
        val startUs = System.nanoTime() / 1_000 - MicrophoneFramer.FRAME_US
        // Old speech is useless, so a phone that stops reading loses audio instead of delaying it.
        if (queuedMicrophoneFrames.incrementAndGet() > MAX_QUEUED_MICROPHONE_FRAMES) {
            queuedMicrophoneFrames.decrementAndGet()
            return
        }
        runLater { live ->
            queuedMicrophoneFrames.decrementAndGet()
            if (openMicrophoneSession == session) {
                val timestamp = ByteArray(8) { (startUs ushr (56 - 8 * it)).toByte() }
                live.send(AapChannel.MICROPHONE, AapId.MEDIA_DATA, timestamp + pcm)
            }
        }
    }

    private fun onSensor(live: AapConnection, message: AapMessage): String? {
        if (message.id != AapId.SENSOR_REQUEST) return null
        live.send(message.channel, AapId.SENSOR_RESPONSE, proto { int(1, 0) })
        when (ProtoMessage.parse(message.body).int(1)) {
            SENSOR_DRIVING_STATUS -> live.send(message.channel, AapId.SENSOR_BATCH, proto { message(13) { int(1, 0) } })
            SENSOR_NIGHT_MODE -> {
                nightSensorOpen = true
                live.send(message.channel, AapId.SENSOR_BATCH, nightReport())
            }
        }
        return null
    }

    private fun nightReport() = proto { message(10) { bool(1, night) } }

    private fun onInput(live: AapConnection, message: AapMessage): String? {
        if (message.id == AapId.KEY_BINDING_REQUEST) live.send(message.channel, AapId.KEY_BINDING_RESPONSE, proto { int(1, 0) })
        return null
    }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 15_000 // The phone pings about once a second.
        const val GOODBYE_TIMEOUT_MS = 1_000L
        const val MICROPHONE_CLOSE_TIMEOUT_MS = 3_000L
        const val FOCUS_CYCLE_GAP_MS = 400L
        const val FOCUS_CYCLE_INTERVAL_MS = 1_000L
        const val KEYFRAME_TIMEOUT_MS = 5_000L
        const val VIDEO_WINDOW = 10
        /** 200 ms at 60 fps. Below that, a link that is only slow would cost frames: 4% of the pings in the car took over 133 ms. */
        const val FLOW_CONTROL_WINDOW = 12
        const val AUDIO_WINDOW = 16
        /** Voice inputs in the car took 2 to 13 s. A long dictation still fits. */
        const val MICROPHONE_LIMIT_SECONDS = 120
        const val MICROPHONE_LIMIT_BYTES = MICROPHONE_LIMIT_SECONDS.toLong() * MicrophoneFramer.BYTES_PER_SECOND
        const val MAX_QUEUED_MICROPHONE_FRAMES = 8 // about 1 s
        const val STATUS_OK = 0L
        const val STATUS_INTERNAL_ERROR = -7L

        /** Ready to send, because there is one for each frame. It covers one frame, as in every known head unit. */
        fun mediaAck(session: Int) = AapConnection.message(AapId.MEDIA_ACK, proto { int(1, session).int(2, 1) })
    }
}
