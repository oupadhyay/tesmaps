package com.tesmaps.aap

import com.tesmaps.net.AnnexBHelper
import com.tesmaps.net.WireFormat
import java.net.InetSocketAddress
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * Head unit side of one Android Auto session, against Android Auto's own developer "head unit server".
 *
 * That server serves one connection at a time and can stop answering if a connection dies without a goodbye,
 * so never probe the port, and always end a session with [stop].
 *
 * Protocol references (GPL-3.0): opencardev/aasdk, YegorkaPomidorka/headswap, MohammedEl-sayedAhmed/Hopscreen.
 */
/**
 * Behavioral feature flags for [AapSession]. Defaults match 0.4.1 exactly so all flags off == 0.4.1.
 * Pure zero-copy/allocation optimizations remain always enabled regardless of flags.
 */
data class AapSessionOptions(
    /** Pace AA MEDIA_ACKs using downstream delivery confirmations (`Flag.FLOW`). */
    val flowControl: Boolean = false,
    /** AA video frame window size advertised in MEDIA_CONFIG (`8` in 0.4.1, `16` with `Flag.AAP_WINDOW`). */
    val videoWindow: Int = 8,
    /** Reorder TLS cipher suites to prefer hardware AES-128-GCM (`Flag.AES128`). */
    val preferAes128: Boolean = false,
    /** Optional per-socket read hook (used by `Flag.QUICK_ACK` to set Linux TCP_QUICKACK after each read). */
    val readHook: ((Socket) -> AapSession.ReadHook)? = null,
)

class AapSession(
    private val identity: HeadUnitIdentity,
    private val video: AapVideoConfig,
    private val listener: Listener,
    private val host: String = "127.0.0.1",
    private val port: Int = 5277,
    /** Without one, Android Auto's requests to open the microphone are refused. */
    private val microphone: AapMicrophone? = null,
    nightMode: Boolean = true,
    private val options: AapSessionOptions = AapSessionOptions(),
) {
    /** Per-socket hook invoked after each raw socket read (e.g. Linux TCP_QUICKACK). */
    interface ReadHook : java.io.Closeable {
        fun afterRead()
    }

    /** Called on the session thread, except for [onStatus] about voice input. */
    interface Listener {
        fun onStatus(message: String)

        /** One Annex-B access unit. A keyframe always starts with SPS and PPS. */
        fun onVideo(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean)

        /**
         * Zero-copy video delivery with at least [WireFormat.VIDEO_HEADER_SIZE] bytes of writable headroom
         * immediately before [payloadOffset]. The buffer is only valid during this call; default delegates to [onVideo].
         */
        fun onVideoBuffer(
            buffer: ByteArray,
            payloadOffset: Int,
            payloadLength: Int,
            timestampUs: Long,
            isKeyframe: Boolean,
        ) {
            onVideo(buffer.copyOfRange(payloadOffset, payloadOffset + payloadLength), timestampUs, isKeyframe)
        }

        /** Called on the send thread with the time since [sendTouch]. */
        fun onTouchSent(delayMs: Double) {}

        /** The last call of a session. [byUser] means that Android Auto was closed on purpose, not that it failed. */
        fun onEnded(reason: String, byUser: Boolean)
    }

    private val sendDispatcher = SendDispatcher(listener)
    /** Opening and closing a recorder can take hundreds of ms, which would hold up the video on the session thread. */
    private val microphoneRunner = Executors.newSingleThreadExecutor { Thread(it, "tesmaps-aap-mic").apply { isDaemon = true } }

    @Volatile private var socket: Socket? = null
    private val openHook = AtomicReference<ReadHook?>(null)
    @Volatile private var connection: AapConnection? = null
    private val stopRequested = AtomicBoolean(false)
    @Volatile private var stopReason: String? = null
    private val stopLock = Any()
    private var stopWatchdog: Thread? = null
    private var sessionEnded = false
    @Volatile private var closedByUser = false
    @Volatile private var ignoreNativeRequestsUntil = 0L
    private var lastFocusCycleMs = Long.MIN_VALUE / 2 // Guarded by this.
    @Volatile private var awaitingKeyframe = false
    @Volatile private var night = nightMode
    @Volatile private var nightSensorOpen = false
    private var codecConfig = ByteArray(0)
    private var keyframeBuf = ByteArray(0)
    private var videoSeen = false
    private val effectiveVideoWindow = options.videoWindow.coerceIn(1, 32)
    private val videoAcks = VideoAcks(effectiveVideoWindow, options.flowControl, video.fps)
    private val ackLock = Any()
    @Volatile private var videoAcksActive = options.flowControl
    private val ackTimerCallback: () -> Unit = {
        synchronized(ackLock) {
            connection?.let { drainDueVideoAcksLocked(it) }
        }
    }
    private val mediaAckPayloads = arrayOfNulls<ByteArray>(16)
    private val defaultMediaAck = proto { int(1, 0).int(2, 1) }
    private val receiveMsg = ReusableAapMessage()
    private val microphoneLock = Any()
    /** Counts up for each voice input. Used only on [microphoneRunner]. */
    private var microphoneSession = 0
    @Volatile private var openMicrophoneSession = 0 // 0 = closed
    private val queuedMicrophoneFrames = AtomicInteger()

    fun start() {
        // This thread carries the video, so it goes before other work. Android maps this to "urgent display".
        Thread(::run, "tesmaps-aap").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
        }.start()
    }

    /** Says goodbye first, so that the head unit server accepts the next connection. */
    fun stop(reason: String = "stopped") {
        if (!stopRequested.compareAndSet(false, true)) return
        stopReason = reason
        val live = connection
        if (live != null) {
            // Send BYEBYE via out-of-band priority flag so it is never dropped or queued behind ring traffic.
            sendDispatcher.requestGoodbye(live)
            // Schedule socket-close watchdog independently of tesmaps-aap-send so a wedged TCP write cannot block stop().
            synchronized(stopLock) {
                if (!sessionEnded) {
                    stopWatchdog = Thread({
                        try {
                            Thread.sleep(GOODBYE_TIMEOUT_MS)
                            closeSocket()
                        } catch (_: InterruptedException) {
                            // Session already ended cleanly before the fallback timeout.
                        }
                    }, "tesmaps-aap-stop").apply {
                        isDaemon = true
                        start()
                    }
                }
            }
        } else {
            closeSocket()
        }
    }

    /** Reports that [frames] more video frames left the phone (used when `options.flowControl` is on). */
    fun onVideoDelivered(frames: Int) {
        if (frames <= 0 || !options.flowControl) return
        synchronized(ackLock) {
            videoAcks.onDelivered(frames, System.nanoTime())
            connection?.let { drainDueVideoAcksLocked(it) }
        }
    }

    /** The client is gone, or a new one came: no reports will follow for the frames so far. Never blocks. */
    fun releaseVideo() {
        if (!options.flowControl) return
        synchronized(ackLock) {
            videoAcks.releaseAll()
            connection?.let { drainDueVideoAcksLocked(it) }
        }
    }

    /** Sets an optional dynamic max FPS ACK-pacing ceiling (`0` or `>= video.fps` disables pacing). */
    fun setMaxFps(fps: Int) {
        val limit = if (fps in 1 until video.fps) fps else 0
        synchronized(ackLock) {
            videoAcks.setMaxFps(limit)
            if (limit > 0) {
                videoAcksActive = true
                connection?.let { drainDueVideoAcksLocked(it) }
            } else if (videoAcksActive) {
                connection?.let { drainDueVideoAcksLocked(it) }
                if (!options.flowControl) {
                    videoAcksActive = false
                }
            }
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
        val live = connection ?: return
        val timestampNs = System.nanoTime()
        sendDispatcher.enqueueTouch(live, timestampNs, action, event, video.width, video.height)
    }

    /** Switches Android Auto between its dark and its light look. */
    fun setNightMode(value: Boolean) {
        if (night == value) return
        night = value
        // Before that, the answer to Android Auto's sensor request carries the value.
        if (nightSensorOpen) runLater { it.send(AapChannel.SENSOR, AapId.SENSOR_BATCH, nightReport()) }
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

    private fun nowMs() = System.nanoTime() / 1_000_000

    private fun sendLater(channel: Int, id: Int, delayMs: Long = 0, build: ProtoWriter.() -> Unit) =
        runLater(delayMs) { it.send(channel, id, proto(build)) }

    /** Tasks without a delay run in the order of the calls. Returns false if dropped due to shutdown or full queue. */
    private fun runLater(delayMs: Long = 0, send: (AapConnection) -> Unit): Boolean {
        val live = connection ?: return false
        return if (delayMs <= 0L) {
            sendDispatcher.post { runCatching { send(live) } }
        } else {
            sendDispatcher.postDelayed(delayMs) { runCatching { send(live) } }
            true
        }
    }

    private fun closeSocket() {
        // Close ReadHook before Socket so a dup'd descriptor (e.g. Linux TCP_QUICKACK) never holds the socket open.
        openHook.getAndSet(null)?.let { runCatching { it.close() } }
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
        val watchdog: Thread?
        synchronized(stopLock) {
            sessionEnded = true
            watchdog = stopWatchdog
            stopWatchdog = null
        }
        watchdog?.interrupt()
        closeSocket()
        sendDispatcher.shutdownNow()
        microphoneRunner.execute { closeMicrophone("the session ended") }
        microphoneRunner.shutdown()
        microphoneRunner.awaitTermination(MICROPHONE_CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        listener.onEnded(stopReason ?: reason, closedByUser)
    }

    private fun serve(): String {
        val tcp = Socket().also { socket = it }
        tcp.tcpNoDelay = true
        runCatching {
            tcp.receiveBufferSize = SOCKET_RECV_BUFFER_BYTES
            tcp.sendBufferSize = SOCKET_SEND_BUFFER_BYTES
        }
        listener.onStatus("Connecting to Android Auto")
        try {
            tcp.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        } catch (t: java.io.IOException) {
            return "Android Auto's head unit server is not running (${t.message})"
        }
        if (stopRequested.get()) return "stopped"
        tcp.soTimeout = READ_TIMEOUT_MS

        try {
            val hook = options.readHook?.invoke(tcp)
            if (hook != null) {
                openHook.set(hook)
                if (stopRequested.get()) return "stopped"
            }

            val afterRead: () -> Unit = if (hook != null) hook::afterRead else NOOP_AFTER_READ
            val live = AapConnection(
                identity.engine(options.preferAes128),
                tcp.getInputStream(),
                tcp.getOutputStream(),
                afterRead = afterRead,
            )
            live.sendPlain(AapId.VERSION_REQUEST, VERSION_REQUEST_PAYLOAD)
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
            if (u16(4) != 0) return "Android Auto refused protocol 1.6 (status ${u16(4)})"
            listener.onStatus("Android Auto protocol ${u16(0)}.${u16(2)}")

            live.handshake()
            live.sendPlain(AapId.AUTH_COMPLETE, AUTH_COMPLETE_PAYLOAD)
            listener.onStatus("Secure link ready")
            sendDispatcher.start()
            connection = live

            val msg = receiveMsg
            while (true) {
                live.receiveInto(msg)
                val end = if (msg.id == AapId.CHANNEL_OPEN_REQUEST && msg.channel != 0) {
                    live.send(msg.channel, AapId.CHANNEL_OPEN_RESPONSE, STATUS_OK_PAYLOAD, control = true)
                    null
                } else {
                    when (msg.channel) {
                        AapConnection.CONTROL_CHANNEL -> onControl(live, msg)
                        AapChannel.VIDEO, AapChannel.SYSTEM_AUDIO -> onMedia(live, msg)
                        AapChannel.MICROPHONE -> onMicrophone(live, msg)
                        AapChannel.SENSOR -> onSensor(live, msg)
                        AapChannel.INPUT -> onInput(live, msg)
                        else -> null
                    }
                }
                if (end != null) return end
            }
        } finally {
            openHook.getAndSet(null)?.let { runCatching { it.close() } }
        }
    }

    /** Returns the reason if the session is over. */
    private fun onControl(live: AapConnection, msg: ReusableAapMessage): String? {
        when (msg.id) {
            AapId.SERVICE_DISCOVERY_REQUEST -> {
                listener.onStatus("Android Auto is starting")
                live.send(0, AapId.SERVICE_DISCOVERY_RESPONSE, serviceDiscoveryResponse(video))
            }
            AapId.PING_REQUEST -> {
                val ts = ProtoMessage.parse(msg.buffer, msg.bodyOffset, msg.bodyLength).long(1) ?: 0L
                live.send(0, AapId.PING_RESPONSE, proto { int(1, ts) })
            }
            AapId.NAV_FOCUS_REQUEST -> live.send(0, AapId.NAV_FOCUS_NOTIFICATION, proto { int(1, 2) })
            AapId.AUDIO_FOCUS_REQUEST -> {
                val state = when (ProtoMessage.parse(msg.buffer, msg.bodyOffset, msg.bodyLength).int(1)) {
                    2 -> 2 // transient
                    3 -> 7 // transient, guidance only
                    4 -> 3 // release: loss
                    else -> 1
                }
                live.send(0, AapId.AUDIO_FOCUS_NOTIFICATION, proto { int(1, state) })
            }
            AapId.BYEBYE_REQUEST -> {
                live.send(0, AapId.BYEBYE_RESPONSE, EMPTY_BYTES)
                closedByUser = true
                return "Android Auto ended the session"
            }
            AapId.BYEBYE_RESPONSE -> return "stopped"
        }
        return null
    }

    private fun onMedia(live: AapConnection, msg: ReusableAapMessage): String? {
        val isVideo = msg.channel == AapChannel.VIDEO
        when (msg.id) {
            AapId.MEDIA_SETUP -> {
                live.send(msg.channel, AapId.MEDIA_CONFIG, proto {
                    int(1, 2) // ready
                    int(2, if (isVideo) effectiveVideoWindow else AUDIO_WINDOW)
                    int(3, 0)
                })
                if (isVideo) live.send(msg.channel, AapId.VIDEO_FOCUS_NOTIFICATION, proto { int(1, 1).bool(2, true) })
            }
            AapId.MEDIA_START -> {
                val sessionId = ProtoMessage.parse(msg.buffer, msg.bodyOffset, msg.bodyLength).int(1) ?: 0
                val payload = proto { int(1, sessionId).int(2, 1) }
                if (isVideo) {
                    synchronized(ackLock) {
                        endVideoStreamLocked(live, payload)
                    }
                } else if (msg.channel in mediaAckPayloads.indices) {
                    mediaAckPayloads[msg.channel] = payload
                }
            }
            AapId.MEDIA_STOP -> {
                if (isVideo) {
                    synchronized(ackLock) {
                        endVideoStreamLocked(live)
                    }
                }
            }
            AapId.MEDIA_CODEC_CONFIG -> {
                if (isVideo) {
                    codecConfig = msg.copyBody()
                    // Route through the same ordered dispatcher path as MEDIA_DATA so session ACKs never reorder.
                    synchronized(ackLock) {
                        acknowledge(live, AapChannel.VIDEO)
                    }
                } else {
                    acknowledge(live, msg.channel)
                }
            }
            AapId.MEDIA_DATA -> {
                if (isVideo) {
                    onVideoMediaData(live, msg)
                } else {
                    acknowledge(live, msg.channel)
                }
            }
            AapId.VIDEO_FOCUS_REQUEST -> {
                val request = ProtoMessage.parse(msg.buffer, msg.bodyOffset, msg.bodyLength)
                val userLeft = request.int(2) == 2 && request.int(3) != 1 // native screen, not "phone screen off"
                // The phone also sends this at startup and in answer to our own focus cycle.
                if (userLeft && videoSeen && nowMs() > ignoreNativeRequestsUntil) {
                    closedByUser = true
                    stop("closed from the Android Auto screen")
                } else {
                    live.send(msg.channel, AapId.VIDEO_FOCUS_NOTIFICATION, proto { int(1, 1).bool(2, false) })
                }
            }
        }
        return null
    }

    private fun onVideoMediaData(live: AapConnection, msg: ReusableAapMessage) {
        val hasPicture = msg.bodyLength > 8
        if (!videoAcksActive) {
            // Fast path when flowControl == false and no maxFps ceiling is active: zero extra locks or timestamps.
            if (hasPicture) {
                onVideoFrame(msg.buffer, msg.bodyOffset, msg.bodyLength, readTimestampUs(msg.buffer, msg.bodyOffset))
            }
            acknowledge(live, AapChannel.VIDEO)
            return
        }

        val timestampUs = if (hasPicture) readTimestampUs(msg.buffer, msg.bodyOffset) else 0L
        // Record the frame BEFORE invoking the listener so a synchronous onVideoDelivered(1) inside onVideoBuffer matches it.
        val now = System.nanoTime()
        synchronized(ackLock) {
            videoAcks.onFrame(now, timestampUs * 1_000L)
            if (!hasPicture && options.flowControl) {
                videoAcks.onDelivered(1, now)
            }
        }
        if (hasPicture) {
            onVideoFrame(msg.buffer, msg.bodyOffset, msg.bodyLength, timestampUs)
        }
        synchronized(ackLock) {
            drainDueVideoAcksLocked(live)
        }
    }

    private fun readTimestampUs(buf: ByteArray, bodyOffset: Int): Long =
        ((buf[bodyOffset].toLong() and 0xFF) shl 56) or
            ((buf[bodyOffset + 1].toLong() and 0xFF) shl 48) or
            ((buf[bodyOffset + 2].toLong() and 0xFF) shl 40) or
            ((buf[bodyOffset + 3].toLong() and 0xFF) shl 32) or
            ((buf[bodyOffset + 4].toLong() and 0xFF) shl 24) or
            ((buf[bodyOffset + 5].toLong() and 0xFF) shl 16) or
            ((buf[bodyOffset + 6].toLong() and 0xFF) shl 8) or
            (buf[bodyOffset + 7].toLong() and 0xFF)

    private fun onVideoFrame(buf: ByteArray, bodyOffset: Int, bodyLength: Int, timestampUs: Long) {
        val payloadOffset = bodyOffset + 8
        val payloadLength = bodyLength - 8
        val naluFlags = AnnexBHelper.inspectFrame(buf, payloadOffset, payloadLength)
        val isKeyframe = (naluFlags and AnnexBHelper.FLAG_IDR) != 0
        if (isKeyframe) awaitingKeyframe = false
        if (!videoSeen) {
            videoSeen = true
            listener.onStatus("Android Auto is on screen")
        }
        // The phone sends SPS and PPS once per stream; a browser that joins later needs them again.
        val config = codecConfig
        if (isKeyframe && (naluFlags and AnnexBHelper.FLAG_SPS) == 0 && config.isNotEmpty()) {
            val totalPayload = config.size + payloadLength
            val needed = WireFormat.VIDEO_HEADER_SIZE + totalPayload
            if (keyframeBuf.size < needed) {
                keyframeBuf = ByteArray(maxOf(needed, keyframeBuf.size * 2))
            }
            System.arraycopy(config, 0, keyframeBuf, WireFormat.VIDEO_HEADER_SIZE, config.size)
            System.arraycopy(buf, payloadOffset, keyframeBuf, WireFormat.VIDEO_HEADER_SIZE + config.size, payloadLength)
            listener.onVideoBuffer(keyframeBuf, WireFormat.VIDEO_HEADER_SIZE, totalPayload, timestampUs, true)
        } else {
            listener.onVideoBuffer(buf, payloadOffset, payloadLength, timestampUs, isKeyframe)
        }
    }

    private fun cachedAckPayload(channel: Int): ByteArray =
        if (channel in mediaAckPayloads.indices) mediaAckPayloads[channel] ?: defaultMediaAck else defaultMediaAck

    private fun acknowledge(live: AapConnection, channel: Int) {
        sendDispatcher.enqueueAck(live, channel, cachedAckPayload(channel))
    }

    /**
     * Emits [count] individual single-frame `MEDIA_ACK`s (int(1, session).int(2, 1)) using the cached [payload].
     * Matches real Android Auto head units (1 frame per ACK) with zero allocation; SendDispatcher coalesces
     * back-to-back ACKs into a single TCP write flush. Caller must hold [ackLock].
     */
    private fun enqueueVideoAcksLocked(live: AapConnection, payload: ByteArray, count: Int) {
        for (i in 0 until count) {
            sendDispatcher.enqueueAck(live, AapChannel.VIDEO, payload)
        }
    }

    /** Sends due video ACKs and arms/clears the nanosecond wakeup timer. Caller must hold [ackLock]. */
    private fun drainDueVideoAcksLocked(live: AapConnection) {
        val now = System.nanoTime()
        val count = videoAcks.take(now)
        if (count > 0) {
            enqueueVideoAcksLocked(live, cachedAckPayload(AapChannel.VIDEO), count)
        }
        val next = videoAcks.nextTakeAt()
        if (next != Long.MAX_VALUE) {
            sendDispatcher.scheduleAckWakeupAt(next, ackTimerCallback)
        } else {
            sendDispatcher.clearAckWakeup()
        }
    }

    /**
     * Android Auto starts each stream with a full window. Flush remaining ACKs of the old stream under its own
     * session ID before switching [mediaAckPayloads] to the new stream. Caller must hold [ackLock].
     */
    private fun endVideoStreamLocked(live: AapConnection, nextPayload: ByteArray? = null) {
        if (videoAcksActive) {
            val oldPayload = cachedAckPayload(AapChannel.VIDEO)
            val remaining = videoAcks.reset(System.nanoTime())
            enqueueVideoAcksLocked(live, oldPayload, remaining)
            sendDispatcher.clearAckWakeup()
        }
        if (nextPayload != null) {
            mediaAckPayloads[AapChannel.VIDEO] = nextPayload
        }
    }

    private fun onMicrophone(live: AapConnection, msg: ReusableAapMessage): String? {
        when (msg.id) {
            AapId.MEDIA_SETUP -> live.send(msg.channel, AapId.MEDIA_CONFIG, proto { int(1, 2).int(2, 1).int(3, 0) })
            AapId.MICROPHONE_REQUEST -> {
                val open = ProtoMessage.parse(msg.buffer, msg.bodyOffset, msg.bodyLength).int(1) == 1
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
        val queued = runLater { live ->
            queuedMicrophoneFrames.decrementAndGet()
            if (openMicrophoneSession == session) {
                val timestamp = ByteArray(8) { (startUs ushr (56 - 8 * it)).toByte() }
                live.send(AapChannel.MICROPHONE, AapId.MEDIA_DATA, timestamp + pcm)
            }
        }
        if (!queued) queuedMicrophoneFrames.decrementAndGet()
    }

    private fun onSensor(live: AapConnection, msg: ReusableAapMessage): String? {
        if (msg.id != AapId.SENSOR_REQUEST) return null
        live.send(msg.channel, AapId.SENSOR_RESPONSE, STATUS_OK_PAYLOAD)
        when (ProtoMessage.parse(msg.buffer, msg.bodyOffset, msg.bodyLength).int(1)) {
            SENSOR_DRIVING_STATUS -> live.send(msg.channel, AapId.SENSOR_BATCH, proto { message(13) { int(1, 0) } })
            SENSOR_NIGHT_MODE -> {
                nightSensorOpen = true
                live.send(msg.channel, AapId.SENSOR_BATCH, nightReport())
            }
        }
        return null
    }

    private fun nightReport() = proto { message(10) { bool(1, night) } }

    private fun onInput(live: AapConnection, msg: ReusableAapMessage): String? {
        if (msg.id == AapId.KEY_BINDING_REQUEST) live.send(msg.channel, AapId.KEY_BINDING_RESPONSE, STATUS_OK_PAYLOAD)
        return null
    }

    /**
     * Single-threaded high-priority outbound dispatcher (`tesmaps-aap-send`) backed by a lock-free
     * Vyukov MPSC ring buffer for zero-allocation, zero-contention touch & media ACK enqueueing,
     * immediate single-item flush, and automatic write coalescing when multiple frames are queued.
     *
     * Deadlock safety: no producer can block indefinitely when the peer stops reading TCP.
     * - [requestGoodbye] uses an out-of-band priority flag checked before the ring.
     * - [enqueueAck] is wait-free and coalesces overflow ACKs per channel if the ring fills.
     * - Stale `TOUCH_ACTION_MOVE` events drop immediately when the ring is full; discrete touch
     *   events and control posts use a bounded wait that aborts immediately on stop/shutdown.
     */
    private class SendDispatcher(private val listener: Listener) {
        private val startLock = Any()
        @Volatile private var thread: Thread? = null
        @Volatile private var stopping = false
        @Volatile private var stopped = false
        private val consumerParked = AtomicBoolean(false)

        // Out-of-band priority goodbye (preempts all queued ring traffic so stop() never stalls or drops BYEBYE).
        private val goodbyePending = AtomicBoolean(false)
        @Volatile private var goodbyeLive: AapConnection? = null

        // Strict-FIFO coalesced overflow ACK queue used only when a stalled peer saturates the ring.
        // Coalesces consecutive runs only for identical (live, channel, payload) so session IDs never merge or reorder.
        private class OverflowAckRun(
            val live: AapConnection,
            val channel: Int,
            val payload: ByteArray,
            var count: Int,
        )
        private val overflowAckLock = Any()
        private val overflowAcks = ArrayDeque<OverflowAckRun>(4)
        @Volatile private var hasOverflowAcks = false

        // Lock-free Vyukov bounded MPSC ring buffer (power of 2 capacity).
        private val producerPos = AtomicLong(0L)
        private val slotSeq = AtomicLongArray(RING_CAPACITY).apply {
            for (i in 0 until RING_CAPACITY) set(i, i.toLong())
        }
        private val slotKind = ByteArray(RING_CAPACITY)
        private val slotChannel = IntArray(RING_CAPACITY)
        private val slotLen = IntArray(RING_CAPACITY)
        private val slotTs = LongArray(RING_CAPACITY)
        private val slotLive = arrayOfNulls<AapConnection>(RING_CAPACITY)
        private val slotBytes = arrayOfNulls<ByteArray>(RING_CAPACITY)
        private val slotAction = arrayOfNulls<() -> Unit>(RING_CAPACITY)
        private val touchSlab = ByteArray(RING_CAPACITY * TOUCH_SLOT_STRIDE)

        // Rare delayed tasks (requestKeyframe 400ms focus re-acquire).
        private class DelayedTask(val dueNs: Long, val action: () -> Unit)
        private val delayedLock = Any()
        private val delayed = ArrayList<DelayedTask>(4)
        @Volatile private var hasDelayed = false

        // Zero-allocation nanosecond wakeup slot for VideoAcks pacing and overdue recovery.
        private val ackTimerDueNs = AtomicLong(Long.MAX_VALUE)
        @Volatile private var ackTimerAction: (() -> Unit)? = null

        // Worker-thread local touch timestamps for current unflushed batch.
        private val batchTouchTs = LongArray(BATCH_LIMIT)

        fun start() {
            if (!stopped && !stopping && thread == null) ensureStarted()
        }

        private fun ensureStarted(): Thread? {
            thread?.let { return it }
            synchronized(startLock) {
                if (stopped) return null
                thread?.let { return it }
                return Thread(::workerLoop, "tesmaps-aap-send").apply {
                    isDaemon = true
                    priority = Thread.MAX_PRIORITY
                    thread = this
                    start()
                }
            }
        }

        private fun wakeConsumer() {
            if (consumerParked.get() && consumerParked.compareAndSet(true, false)) {
                LockSupport.unpark(thread)
            }
        }

        /** Non-blocking slot claim; returns -1L immediately if the ring is full or stopping. */
        private fun tryClaimSlot(): Long {
            while (true) {
                if (stopped || stopping) return -1L
                val pos = producerPos.get()
                val idx = (pos and RING_MASK).toInt()
                val diff = slotSeq.get(idx) - pos
                if (diff == 0L) {
                    if (producerPos.compareAndSet(pos, pos + 1L)) return pos
                } else if (diff < 0L) {
                    wakeConsumer()
                    return -1L
                }
            }
        }

        /** Bounded slot claim for discrete touches and control posts; never blocks indefinitely on a wedged socket. */
        private fun claimSlotBounded(maxWaitNs: Long): Long {
            var deadlineNs = 0L
            var spins = 0
            while (true) {
                if (stopped || stopping) return -1L
                val pos = producerPos.get()
                val idx = (pos and RING_MASK).toInt()
                val diff = slotSeq.get(idx) - pos
                if (diff == 0L) {
                    if (producerPos.compareAndSet(pos, pos + 1L)) return pos
                } else if (diff < 0L) {
                    wakeConsumer()
                    val now = System.nanoTime()
                    if (deadlineNs == 0L) {
                        deadlineNs = now + maxWaitNs
                    } else if (now - deadlineNs >= 0L) {
                        return -1L
                    }
                    if (++spins < 64) {
                        Thread.onSpinWait()
                    } else if (spins < 256) {
                        Thread.yield()
                    } else {
                        LockSupport.parkNanos(50_000L)
                    }
                }
            }
        }

        fun requestGoodbye(live: AapConnection) {
            stopping = true
            ackTimerDueNs.set(Long.MAX_VALUE)
            if (stopped) return
            if (thread == null) ensureStarted() ?: return
            goodbyeLive = live
            goodbyePending.set(true)
            wakeConsumer()
        }

        fun enqueueTouch(
            live: AapConnection,
            timestampNs: Long,
            action: Int,
            event: WireFormat.TouchEvent,
            videoWidth: Int,
            videoHeight: Int,
        ) {
            if (stopped || stopping) return
            if (thread == null) ensureStarted() ?: return
            // Drop stale MOVE immediately if ring is saturated; give discrete touch edges a short bounded wait.
            val pos = if (event.action == WireFormat.TOUCH_ACTION_MOVE) {
                tryClaimSlot()
            } else {
                claimSlotBounded(DISCRETE_WAIT_NS)
            }
            if (pos < 0L) return
            val idx = (pos and RING_MASK).toInt()
            slotKind[idx] = KIND_TOUCH
            slotChannel[idx] = AapChannel.INPUT
            slotLive[idx] = live
            slotTs[idx] = timestampNs

            val pointers = event.pointers
            if (pointers.size == 1) {
                // Fast path: 1-pointer touch report is always <= 61 bytes (fits inside 64B slab slot).
                slotBytes[idx] = null
                slotLen[idx] = encodeSinglePointerTouchInto(
                    touchSlab,
                    idx * TOUCH_SLOT_STRIDE,
                    timestampNs,
                    action,
                    event.actionIndex,
                    pointers[0],
                    videoWidth,
                    videoHeight,
                )
            } else {
                val encodedSize = touchReportSize(timestampNs, action, event, videoWidth, videoHeight)
                slotLen[idx] = encodedSize
                if (encodedSize <= TOUCH_SLOT_STRIDE) {
                    slotBytes[idx] = null
                    encodeTouchReportInto(
                        touchSlab,
                        idx * TOUCH_SLOT_STRIDE,
                        timestampNs,
                        action,
                        event,
                        videoWidth,
                        videoHeight,
                    )
                } else {
                    val overflow = ByteArray(encodedSize)
                    encodeTouchReportInto(overflow, 0, timestampNs, action, event, videoWidth, videoHeight)
                    slotBytes[idx] = overflow
                }
            }
            // Sequential-consistent release pairs with consumerParked Dekker check.
            slotSeq.set(idx, pos + 1L)
            wakeConsumer()
        }

        fun enqueueAck(live: AapConnection, channel: Int, payload: ByteArray) {
            if (stopped || stopping) return
            if (thread == null) ensureStarted() ?: return
            // Fast path: ring has room and no earlier overflow ACKs are pending behind it.
            if (!hasOverflowAcks) {
                val pos = tryClaimSlot()
                if (pos >= 0L) {
                    val idx = (pos and RING_MASK).toInt()
                    slotKind[idx] = KIND_ACK
                    slotChannel[idx] = channel
                    slotLive[idx] = live
                    slotBytes[idx] = payload
                    slotLen[idx] = payload.size
                    slotSeq.set(idx, pos + 1L)
                    wakeConsumer()
                    return
                }
            }
            // Ring saturated (or earlier overflow ACKs still draining): preserve strict FIFO & session-ID isolation.
            synchronized(overflowAckLock) {
                if (stopped || stopping) return
                val tail = overflowAcks.peekLast()
                if (tail != null && tail.live === live && tail.channel == channel && tail.payload === payload) {
                    tail.count++
                } else {
                    overflowAcks.addLast(OverflowAckRun(live, channel, payload, 1))
                }
                hasOverflowAcks = true
            }
            wakeConsumer()
        }

        fun post(action: () -> Unit): Boolean {
            if (stopped || stopping) return false
            if (thread == null) ensureStarted() ?: return false
            val pos = claimSlotBounded(DISCRETE_WAIT_NS)
            if (pos < 0L) return false
            val idx = (pos and RING_MASK).toInt()
            slotKind[idx] = KIND_ACTION
            slotAction[idx] = action
            slotSeq.set(idx, pos + 1L)
            wakeConsumer()
            return true
        }

        fun postDelayed(delayMs: Long, action: () -> Unit) {
            if (stopped || stopping) return
            if (thread == null) ensureStarted() ?: return
            val dueNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMs)
            synchronized(delayedLock) {
                if (stopped || stopping) return
                delayed.add(DelayedTask(dueNs, action))
                hasDelayed = true
            }
            wakeConsumer()
        }

        fun scheduleAckWakeupAt(dueNs: Long, action: () -> Unit) {
            if (stopped || stopping) return
            if (thread == null) ensureStarted() ?: return
            ackTimerAction = action
            val prev = ackTimerDueNs.getAndSet(dueNs)
            if (prev == Long.MAX_VALUE || (dueNs - prev) < 0L) {
                wakeConsumer()
            }
        }

        fun clearAckWakeup() {
            ackTimerDueNs.set(Long.MAX_VALUE)
        }

        fun shutdownNow() {
            stopping = true
            stopped = true
            goodbyePending.set(false)
            goodbyeLive = null
            ackTimerDueNs.set(Long.MAX_VALUE)
            ackTimerAction = null
            synchronized(overflowAckLock) {
                overflowAcks.clear()
                hasOverflowAcks = false
            }
            synchronized(delayedLock) {
                delayed.clear()
                hasDelayed = false
            }
            val worker = synchronized(startLock) { thread }
            if (worker != null) {
                LockSupport.unpark(worker)
                worker.interrupt()
            }
        }

        private fun pollDueDelayed(): (() -> Unit)? {
            if (!hasDelayed) return null
            synchronized(delayedLock) {
                if (delayed.isEmpty()) {
                    hasDelayed = false
                    return null
                }
                val now = System.nanoTime()
                var bestIdx = -1
                var bestDue = Long.MAX_VALUE
                for (i in 0 until delayed.size) {
                    val d = delayed[i].dueNs
                    if (d <= now && d < bestDue) {
                        bestDue = d
                        bestIdx = i
                    }
                }
                if (bestIdx < 0) return null
                val action = delayed.removeAt(bestIdx).action
                if (delayed.isEmpty()) hasDelayed = false
                return action
            }
        }

        private fun nextDelayedWaitNs(): Long {
            var waitNs = Long.MAX_VALUE
            val ackDue = ackTimerDueNs.get()
            if (ackDue != Long.MAX_VALUE && !stopping) {
                waitNs = ackDue - System.nanoTime()
                if (waitNs <= 0L) return 0L
            }
            if (!hasDelayed) return waitNs
            synchronized(delayedLock) {
                if (delayed.isEmpty()) {
                    hasDelayed = false
                    return waitNs
                }
                val now = System.nanoTime()
                for (i in 0 until delayed.size) {
                    val d = delayed[i].dueNs - now
                    if (d < waitNs) waitNs = d
                }
                return waitNs
            }
        }

        private fun drainOverflowAcks() {
            while (!stopped && !goodbyePending.get()) {
                val run = synchronized(overflowAckLock) {
                    val head = overflowAcks.pollFirst()
                    if (head == null) {
                        hasOverflowAcks = false
                    }
                    head
                } ?: return
                val live = run.live
                val ch = run.channel
                val payload = run.payload
                var remaining = run.count
                while (remaining > 0 && !stopped && !goodbyePending.get()) {
                    val chunk = minOf(remaining, BATCH_LIMIT)
                    var failed = false
                    synchronized(live.sendLock) {
                        for (i in 0 until chunk) {
                            try {
                                live.sendNoFlushLocked(ch, AapId.MEDIA_ACK, payload, 0, payload.size)
                            } catch (_: Throwable) {
                                failed = true
                                break
                            }
                        }
                        if (!failed) {
                            try {
                                live.flushLocked()
                            } catch (_: Throwable) {
                                failed = true
                            }
                        }
                    }
                    if (failed) return
                    remaining -= chunk
                }
            }
        }

        private fun workerLoop() {
            var cPos = 0L
            while (!stopped) {
                // 0. Priority out-of-band BYEBYE_REQUEST preempts all delayed and queued ring traffic.
                if (goodbyePending.compareAndSet(true, false)) {
                    val gl = goodbyeLive
                    goodbyeLive = null
                    if (gl != null) {
                        runCatching { gl.send(0, AapId.BYEBYE_REQUEST, BYEBYE_PAYLOAD) }
                    }
                    continue
                }

                // 1a. Run any due VideoAcks pacing or overdue-recovery callback.
                val ackDue = ackTimerDueNs.get()
                if (ackDue != Long.MAX_VALUE && !stopping) {
                    if (System.nanoTime() - ackDue >= 0L && ackTimerDueNs.compareAndSet(ackDue, Long.MAX_VALUE)) {
                        ackTimerAction?.let { runCatching { it.invoke() } }
                        continue
                    }
                }

                // 1b. Run any due delayed task.
                val due = pollDueDelayed()
                if (due != null) {
                    runCatching { due.invoke() }
                    continue
                }

                // 2. Check next ring slot.
                val firstIdx = (cPos and RING_MASK).toInt()
                if (slotSeq.get(firstIdx) == cPos + 1L) {
                    val firstKind = slotKind[firstIdx]
                    if (firstKind == KIND_ACTION) {
                        val action = slotAction[firstIdx]
                        slotAction[firstIdx] = null
                        slotSeq.set(firstIdx, cPos + RING_CAPACITY)
                        cPos++
                        if (action != null) runCatching { action.invoke() }
                        continue
                    }

                    // Drain up to BATCH_LIMIT ready touch/ACK items directly under a single sendLock acquisition.
                    val live = slotLive[firstIdx]
                    var touchCount = 0
                    var batchItems = 0
                    var failed = false
                    if (live != null) {
                        synchronized(live.sendLock) {
                            while (batchItems < BATCH_LIMIT && !goodbyePending.get()) {
                                val idx = (cPos and RING_MASK).toInt()
                                if (slotSeq.get(idx) != cPos + 1L) break
                                val kind = slotKind[idx]
                                if (kind == KIND_ACTION || slotLive[idx] !== live) break
                                val channel = slotChannel[idx]
                                val len = slotLen[idx]
                                val bytes = slotBytes[idx]
                                val ts = slotTs[idx]
                                if (!failed) {
                                    val id = if (kind == KIND_TOUCH) AapId.INPUT_REPORT else AapId.MEDIA_ACK
                                    try {
                                        if (bytes != null) {
                                            live.sendNoFlushLocked(channel, id, bytes, 0, len)
                                        } else {
                                            live.sendNoFlushLocked(channel, id, touchSlab, idx * TOUCH_SLOT_STRIDE, len)
                                        }
                                    } catch (_: Throwable) {
                                        failed = true
                                    }
                                }
                                slotLive[idx] = null
                                slotBytes[idx] = null
                                slotSeq.set(idx, cPos + RING_CAPACITY)
                                cPos++
                                batchItems++
                                if (kind == KIND_TOUCH) {
                                    batchTouchTs[touchCount++] = ts
                                }
                            }
                            if (!failed) {
                                try {
                                    live.flushLocked()
                                } catch (_: Throwable) {
                                    failed = true
                                }
                            }
                        }
                        if (!failed && touchCount > 0) {
                            val flushedNs = System.nanoTime()
                            for (i in 0 until touchCount) {
                                listener.onTouchSent((flushedNs - batchTouchTs[i]) / 1_000_000.0)
                            }
                        }
                    } else {
                        slotBytes[firstIdx] = null
                        slotSeq.set(firstIdx, cPos + RING_CAPACITY)
                        cPos++
                    }
                    continue
                }

                // 3. Drain any overflow ACKs coalesced while the ring was saturated.
                if (hasOverflowAcks) {
                    drainOverflowAcks()
                    continue
                }

                // 4. Ring is empty: brief spin before parking to avoid futex overhead on back-to-back events.
                var spun = false
                for (s in 0 until IDLE_SPINS) {
                    if (stopped || goodbyePending.get() || hasOverflowAcks || slotSeq.get(firstIdx) == cPos + 1L) {
                        spun = true
                        break
                    }
                    Thread.onSpinWait()
                }
                if (spun) continue

                // 5. Dekker publish-and-recheck before parking (zero lost wakeups).
                consumerParked.set(true)
                if (stopped || goodbyePending.get() || hasOverflowAcks || slotSeq.get(firstIdx) == cPos + 1L) {
                    consumerParked.set(false)
                    continue
                }
                val waitNs = nextDelayedWaitNs()
                if (waitNs <= 0L) {
                    consumerParked.set(false)
                    continue
                }
                if (waitNs == Long.MAX_VALUE) {
                    LockSupport.park()
                } else {
                    LockSupport.parkNanos(waitNs)
                }
                consumerParked.set(false)
                // Clear interrupt flag if woken during shutdown check.
                if (Thread.interrupted() && stopped) return
            }
        }

        private companion object {
            const val KIND_ACTION: Byte = 0
            const val KIND_TOUCH: Byte = 1
            const val KIND_ACK: Byte = 2
            const val RING_CAPACITY = 2048
            const val RING_MASK = (RING_CAPACITY - 1).toLong()
            const val TOUCH_SLOT_STRIDE = 64
            const val BATCH_LIMIT = 64
            const val IDLE_SPINS = 64
            const val OVERFLOW_ACK_CHANNELS = 16
            const val DISCRETE_WAIT_NS = 5_000_000L // 5 ms bounded wait for discrete touches/control posts
        }
    }

    internal companion object {
        const val CONNECT_TIMEOUT_MS = 5_000
        const val READ_TIMEOUT_MS = 15_000 // The phone pings about once a second.
        const val GOODBYE_TIMEOUT_MS = 1_000L
        const val MICROPHONE_CLOSE_TIMEOUT_MS = 3_000L
        const val FOCUS_CYCLE_GAP_MS = 400L
        const val FOCUS_CYCLE_INTERVAL_MS = 1_000L
        const val KEYFRAME_TIMEOUT_MS = 5_000L
        const val VIDEO_WINDOW = 8
        const val AUDIO_WINDOW = 16
        const val SOCKET_RECV_BUFFER_BYTES = 256 * 1024
        const val SOCKET_SEND_BUFFER_BYTES = 64 * 1024
        /** Voice inputs in the car took 2 to 13 s. A long dictation still fits. */
        const val MICROPHONE_LIMIT_SECONDS = 120
        const val MICROPHONE_LIMIT_BYTES = MICROPHONE_LIMIT_SECONDS.toLong() * MicrophoneFramer.BYTES_PER_SECOND
        const val MAX_QUEUED_MICROPHONE_FRAMES = 8 // about 1 s
        const val STATUS_OK = 0L
        const val STATUS_INTERNAL_ERROR = -7L

        private val NOOP_AFTER_READ: () -> Unit = {}
        private val EMPTY_BYTES = ByteArray(0)
        private val VERSION_REQUEST_PAYLOAD = AapConnection.u16(1) + AapConnection.u16(6)
        private val AUTH_COMPLETE_PAYLOAD = proto { int(1, 0) }
        private val STATUS_OK_PAYLOAD = proto { int(1, 0) }
        private val BYEBYE_PAYLOAD = proto { int(1, 1) }

        internal fun scaleCoord(norm: Int, size: Int): Int =
            (norm.coerceIn(0, 65535).toLong() * (size - 1) / 65535).toInt()

        internal fun touchReportSize(
            timestampNs: Long,
            action: Int,
            event: WireFormat.TouchEvent,
            videoWidth: Int,
            videoHeight: Int,
        ): Int {
            val touchEventLen = touchEventBodySize(action, event, videoWidth, videoHeight)
            return 1 + varintSize(timestampNs) + 1 + varintSize(touchEventLen.toLong()) + touchEventLen
        }

        private fun touchEventBodySize(
            action: Int,
            event: WireFormat.TouchEvent,
            videoWidth: Int,
            videoHeight: Int,
        ): Int {
            val pointers = event.pointers
            var len = 0
            for (i in 0 until pointers.size) {
                val p = pointers[i]
                val x = scaleCoord(p.xNorm, videoWidth).toLong()
                val y = scaleCoord(p.yNorm, videoHeight).toLong()
                val id = p.pointerId.toLong()
                val ptrLen = 3 + varintSize(x) + varintSize(y) + varintSize(id)
                len += 1 + varintSize(ptrLen.toLong()) + ptrLen
            }
            len += 1 + varintSize(event.actionIndex.toLong())
            len += 1 + varintSize(action.toLong())
            return len
        }

        /**
         * Single-pass zero-allocation encoder for 1-pointer touch reports (the 99% hot path).
         */
        internal fun encodeSinglePointerTouchInto(
            out: ByteArray,
            offset: Int,
            timestampNs: Long,
            action: Int,
            actionIndex: Int,
            pointer: WireFormat.TouchPointer,
            videoWidth: Int,
            videoHeight: Int,
        ): Int {
            val x = scaleCoord(pointer.xNorm, videoWidth).toLong()
            val y = scaleCoord(pointer.yNorm, videoHeight).toLong()
            val id = pointer.pointerId.toLong()
            val ptrLen = 3 + varintSize(x) + varintSize(y) + varintSize(id)
            val touchEventLen = 1 + varintSize(ptrLen.toLong()) + ptrLen +
                1 + varintSize(actionIndex.toLong()) +
                1 + varintSize(action.toLong())

            var pos = offset
            out[pos++] = 0x08
            pos = writeVarint(out, pos, timestampNs)
            out[pos++] = 0x1A
            pos = writeVarint(out, pos, touchEventLen.toLong())
            out[pos++] = 0x0A
            pos = writeVarint(out, pos, ptrLen.toLong())
            out[pos++] = 0x08
            pos = writeVarint(out, pos, x)
            out[pos++] = 0x10
            pos = writeVarint(out, pos, y)
            out[pos++] = 0x18
            pos = writeVarint(out, pos, id)
            out[pos++] = 0x10
            pos = writeVarint(out, pos, actionIndex.toLong())
            out[pos++] = 0x18
            pos = writeVarint(out, pos, action.toLong())
            return pos - offset
        }

        /**
         * Encodes an AAP `INPUT_REPORT` protobuf directly into [out] at [offset] with zero allocations.
         * Returns the exact number of bytes written (matches [proto] byte-for-byte).
         */
        internal fun encodeTouchReportInto(
            out: ByteArray,
            offset: Int,
            timestampNs: Long,
            action: Int,
            event: WireFormat.TouchEvent,
            videoWidth: Int,
            videoHeight: Int,
        ): Int {
            val touchEventLen = touchEventBodySize(action, event, videoWidth, videoHeight)
            var pos = offset
            out[pos++] = 0x08 // field 1 (timestampNs), varint
            pos = writeVarint(out, pos, timestampNs)
            out[pos++] = 0x1A // field 3 (touch_event), length-delimited
            pos = writeVarint(out, pos, touchEventLen.toLong())

            val pointers = event.pointers
            for (i in 0 until pointers.size) {
                val p = pointers[i]
                val x = scaleCoord(p.xNorm, videoWidth).toLong()
                val y = scaleCoord(p.yNorm, videoHeight).toLong()
                val id = p.pointerId.toLong()
                val ptrLen = 3 + varintSize(x) + varintSize(y) + varintSize(id)
                out[pos++] = 0x0A // field 1 (pointer_data), length-delimited
                pos = writeVarint(out, pos, ptrLen.toLong())
                out[pos++] = 0x08 // field 1 (x), varint
                pos = writeVarint(out, pos, x)
                out[pos++] = 0x10 // field 2 (y), varint
                pos = writeVarint(out, pos, y)
                out[pos++] = 0x18 // field 3 (pointer_id), varint
                pos = writeVarint(out, pos, id)
            }

            out[pos++] = 0x10 // field 2 (action_index), varint
            pos = writeVarint(out, pos, event.actionIndex.toLong())
            out[pos++] = 0x18 // field 3 (action), varint
            pos = writeVarint(out, pos, action.toLong())
            return pos - offset
        }
    }
}
