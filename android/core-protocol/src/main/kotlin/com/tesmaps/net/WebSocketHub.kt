package com.tesmaps.net

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.Base64
import java.util.Locale

/** Events from the connected browser. The WebTransport and WebSocket servers both report through this. */
interface ClientCallback {
    fun onClientConnected(remoteAddr: String)
    fun onClientDisconnected(reason: String)
    fun onControlMessage(jsonUtf8: ByteArray)
    fun onTouchEvent(touchBytes: ByteArray)
}

/**
 * TCP fallback for WebTransport: the same payloads over one WebSocket on the web page's own port.
 *
 * Each binary message is one [WireFormat] payload. Its first byte tells them apart: 0x01 video, 0x02 audio,
 * 0x10 touch, `{` JSON. One client is active at a time; a new client replaces the old one.
 */
class WebSocketHub(
    private val callback: ClientCallback,
    private val log: (String) -> Unit = {},
    /** Frames that may wait for the car. Asked for each new connection. Defaults to 60 (0.4.1). */
    private val videoCapacity: () -> Int = { SHORT_VIDEO_QUEUE },
    /**
     * Called on a network thread when accepted video frames have left the phone or been evicted.
     * Kept as a constructor callback so [ClientCallback] stays source-compatible with `core-net`.
     */
    private val onVideoDelivered: (Int) -> Unit = {},
    private val token: () -> String?,
) {
    private val lock = Any()
    private val lifecycleLock = Any()
    @Volatile
    private var active: Session? = null

    fun sendVideo(frame: ByteArray, isKeyframe: Boolean): Boolean = active?.offerVideo(frame, isKeyframe) ?: false

    /** Zero-allocation slice enqueue using per-session recycled video buffers with in-place WS header headroom. */
    fun sendVideoSlice(buffer: ByteArray, offset: Int, length: Int, isKeyframe: Boolean): Boolean {
        if (offset < 0 || length < 0 || offset > buffer.size - length) return false
        return active?.offerVideoSlice(buffer, offset, length, isKeyframe) ?: false
    }

    fun sendAudio(frame: ByteArray): Boolean = active?.offer(frame, isAudio = true) ?: false
    fun sendControl(jsonUtf8: ByteArray): Boolean = active?.offer(jsonUtf8, isAudio = false) ?: false

    fun disconnect(reason: String) {
        synchronized(lifecycleLock) {
            val session = synchronized(lock) {
                val old = active
                active = null
                old?.deactivateLocked()
                old
            } ?: return
            session.close()
            callback.onClientDisconnected(reason)
        }
    }

    /** Completes the upgrade on [socket] and serves it until it closes. [raw] is the TCP socket below TLS. */
    internal fun serve(raw: Socket, socket: Socket, input: InputStream, head: RequestHead) {
        raw.tcpNoDelay = true
        // What the kernel holds counts as delivered, so keep the send buffer bounded to a few frames.
        runCatching { raw.sendBufferSize = SEND_BUFFER_BYTES }
        runCatching { raw.trafficClass = DSCP_AF41 }
        val out = socket.getOutputStream()
        val key = head.headers["sec-websocket-key"]
        val status = when {
            head.method != "GET" || head.headers["upgrade"]?.lowercase(Locale.ROOT) != "websocket" ||
                head.headers["sec-websocket-version"] != "13" || key == null -> "400 Bad Request"
            !isAuthorized(head.target) -> "403 Forbidden"
            else -> null
        }
        if (status != null || key == null) {
            log("websocket refused: $status")
            out.write("HTTP/1.1 $status\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII))
            out.flush()
            return
        }
        out.write(
            (
                "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: ${acceptKey(key)}\r\n\r\n"
                ).toByteArray(Charsets.US_ASCII),
        )
        out.flush()
        // The browser pings every 2 s, so a silent socket is a dead one.
        socket.soTimeout = IDLE_TIMEOUT_MS

        val session = Session(raw, out)
        synchronized(lifecycleLock) {
            // Clear active FIRST under lock so no frames enqueue into the new session during replacement
            // and no stale delivery callback from the old session can fire after disconnect/reconnect.
            val previous = synchronized(lock) {
                val old = active
                active = null
                old?.deactivateLocked()
                old
            }
            if (previous != null) {
                previous.closeAsReplaced()
                callback.onClientDisconnected("replaced by new client")
            }
            synchronized(lock) {
                active = session
            }
            callback.onClientConnected("${raw.inetAddress.hostAddress}:${raw.port}")
        }
        Thread(session::writeLoop, "tesmaps-ws-write").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY // It carries the video.
        }.start()
        val reason = try {
            session.readLoop(DataInputStream(input))
        } catch (t: Throwable) {
            t.message ?: t.javaClass.simpleName
        }
        session.close()
        synchronized(lifecycleLock) {
            val wasActive = synchronized(lock) {
                val owned = active === session
                if (owned) {
                    active = null
                    session.deactivateLocked()
                }
                owned
            }
            if (wasActive) callback.onClientDisconnected(reason)
        }
    }

    /** True if the `auth` parameter in [target] proves knowledge of the pairing code. */
    internal fun isAuthorized(target: String): Boolean {
        val expected = token() ?: return false
        val queryStart = target.indexOf('?')
        if (queryStart < 0) return false
        var pos = queryStart + 1
        val len = target.length
        while (pos <= len) {
            val amp = target.indexOf('&', pos).let { if (it < 0) len else it }
            if (amp - pos >= 5 && target.regionMatches(pos, "auth=", 0, 5)) {
                val given = target.substring(pos + 5, amp)
                return MessageDigest.isEqual(expected.toByteArray(), given.toByteArray())
            }
            pos = amp + 1
        }
        return false
    }

    /**
     * Pooled video buffer reserves [WS_HEADER_HEADROOM] (10) bytes before the payload so the writer
     * frames the WebSocket header in-place and sends the entire frame in one single `socket.write()`
     * syscall without a `BufferedOutputStream` copy.
     */
    private class VideoSlot(var buf: ByteArray, var length: Int = 0, var pooled: Boolean = true)

    private class ControlItem(val opcode: Int, val payload: ByteArray)

    private inner class Session(private val raw: Socket, private val out: OutputStream) {
        private val capacity = videoCapacity().coerceAtLeast(1)
        private val maxPoolSlots = capacity + 4

        // Guarded by [monitor].
        private val monitor = Object()
        private val control = ArrayDeque<ControlItem>()
        private val audio = ArrayDeque<ByteArray>()
        private val video = ArrayDeque<VideoSlot>(capacity)
        private val videoPool = ArrayDeque<VideoSlot>(maxPoolSlots)
        private var waitingForKeyframe = false
        private var closed = false
        private var replaced = false
        // Guarded by [lock]. Set when this session ceases to be [active] so late delivery reports are suppressed.
        private var deactivated = false

        // Writer-thread-only reusable single-write buffer for control, audio, and unpooled frames.
        private var txBuf = ByteArray(4096)

        /** Must be called while holding [lock]. */
        fun deactivateLocked() {
            deactivated = true
        }

        private fun reportDelivered(frames: Int) {
            if (frames <= 0) return
            // Synchronized with [lock] so a replaced/closed session can never deliver a callback after
            // [active] has been cleared or reassigned to a newer client.
            synchronized(lock) {
                if (active === this && !deactivated) {
                    onVideoDelivered(frames)
                }
            }
        }

        fun offer(message: ByteArray, isAudio: Boolean): Boolean = synchronized(monitor) {
            if (isAudio) {
                if (closed || audio.size >= AUDIO_CAPACITY) return false
                audio.add(message)
            } else {
                if (closed || control.size >= CONTROL_CAPACITY) return false
                control.add(ControlItem(OP_BINARY, message))
            }
            monitor.notifyAll()
            true
        }

        private fun offerControlFrame(opcode: Int, payload: ByteArray): Boolean = synchronized(monitor) {
            if (closed || control.size >= CONTROL_CAPACITY) return false
            control.add(ControlItem(opcode, payload))
            monitor.notifyAll()
            true
        }

        fun offerVideo(frame: ByteArray, isKeyframe: Boolean): Boolean {
            val evicted: Int
            synchronized(monitor) {
                if (closed) return false
                evicted = if (isKeyframe) {
                    val cleared = if (video.size >= capacity || waitingForKeyframe) clearVideoLocked() else 0
                    waitingForKeyframe = false
                    cleared
                } else if (waitingForKeyframe || video.size >= capacity) {
                    waitingForKeyframe = true
                    return false
                } else {
                    0
                }
                video.add(VideoSlot(frame, frame.size, pooled = false))
                monitor.notifyAll()
            }
            if (evicted > 0) reportDelivered(evicted)
            return true
        }

        fun offerVideoSlice(buffer: ByteArray, offset: Int, length: Int, isKeyframe: Boolean): Boolean {
            if (offset < 0 || length < 0 || offset > buffer.size - length) return false
            // 1. Check capacity & grab a pooled slot under lock (O(1), no copy while holding lock).
            val recycled: VideoSlot? = synchronized(monitor) {
                if (closed) return false
                if (!isKeyframe && (waitingForKeyframe || video.size >= capacity)) {
                    waitingForKeyframe = true
                    return false
                }
                videoPool.poll()
            }

            // 2. Copy payload at [WS_HEADER_HEADROOM] outside the lock so control/audio/writeLoop never stall.
            val needed = WS_HEADER_HEADROOM + length
            val slot = if (recycled != null) {
                if (recycled.buf.size < needed) {
                    recycled.buf = ByteArray(pooledBufferSize(needed))
                }
                recycled.length = length
                recycled.pooled = true
                recycled
            } else {
                VideoSlot(ByteArray(pooledBufferSize(needed)), length, pooled = true)
            }
            if (length > 0) {
                System.arraycopy(buffer, offset, slot.buf, WS_HEADER_HEADROOM, length)
            }

            // 3. Enqueue under lock; recycle immediately if state changed during copy.
            val evicted: Int
            synchronized(monitor) {
                if (closed) {
                    recycleSlotLocked(slot)
                    return false
                }
                evicted = if (isKeyframe) {
                    val cleared = if (video.size >= capacity || waitingForKeyframe) clearVideoLocked() else 0
                    waitingForKeyframe = false
                    cleared
                } else if (waitingForKeyframe || video.size >= capacity) {
                    waitingForKeyframe = true
                    recycleSlotLocked(slot)
                    return false
                } else {
                    0
                }
                video.add(slot)
                monitor.notifyAll()
            }
            if (evicted > 0) reportDelivered(evicted)
            return true
        }

        private fun clearVideoLocked(): Int {
            var evicted = 0
            while (true) {
                val dropped = video.poll() ?: break
                recycleSlotLocked(dropped)
                evicted++
            }
            return evicted
        }

        private fun recycleSlotLocked(slot: VideoSlot) {
            if (!slot.pooled) return
            if (videoPool.size < maxPoolSlots && slot.buf.size <= MAX_POOLED_BUFFER_BYTES) {
                slot.length = 0
                videoPool.add(slot)
            }
        }

        /** Closes the TCP socket directly: closing TLS could block behind a stalled write. */
        fun close() {
            synchronized(monitor) {
                closed = true
                clearVideoLocked()
                videoPool.clear()
                monitor.notifyAll()
            }
            runCatching { raw.close() }
        }

        /**
         * Tells the old page why, so that it does not reconnect and take the stream back. Its answer ends the
         * read loop; the timer covers a page that no longer answers.
         */
        fun closeAsReplaced() {
            synchronized(monitor) {
                closed = true
                replaced = true
                clearVideoLocked()
                videoPool.clear()
                monitor.notifyAll()
            }
            Thread({
                Thread.sleep(CLOSE_TIMEOUT_MS)
                close()
            }, "tesmaps-ws-close").apply { isDaemon = true }.start()
        }

        fun writeLoop() {
            try {
                var toRecycle: VideoSlot? = null
                while (true) {
                    var ctrlItem: ControlItem? = null
                    var audioBytes: ByteArray? = null
                    var videoSlot: VideoSlot? = null

                    synchronized(monitor) {
                        toRecycle?.let {
                            if (!closed) recycleSlotLocked(it)
                            toRecycle = null
                        }
                        while (!closed) {
                            ctrlItem = control.poll()
                            if (ctrlItem != null) break
                            audioBytes = audio.poll()
                            if (audioBytes != null) break
                            videoSlot = video.poll()
                            if (videoSlot != null) break
                            monitor.wait()
                        }
                    }

                    if (ctrlItem != null) {
                        val item = ctrlItem!!
                        writeCopiedFrame(item.opcode, item.payload)
                    } else if (audioBytes != null) {
                        writeCopiedFrame(OP_BINARY, audioBytes!!)
                    } else if (videoSlot != null) {
                        val slot = videoSlot!!
                        if (slot.pooled) {
                            writeInPlaceVideoFrame(slot)
                            toRecycle = slot
                        } else {
                            writeCopiedFrame(OP_BINARY, slot.buf)
                        }
                        reportDelivered(1)
                    } else {
                        break
                    }
                }
                if (synchronized(monitor) { replaced }) {
                    writeCloseFrame(byteArrayOf((CLOSE_REPLACED shr 8).toByte(), CLOSE_REPLACED.toByte()))
                }
            } catch (t: Throwable) {
                log("websocket write ended: ${t.message}")
                close()
            }
        }

        /** Writes WS header directly into [slot]'s 10-byte headroom and sends in one single socket write. */
        private fun writeInPlaceVideoFrame(slot: VideoSlot) {
            val length = slot.length
            val headerLen = headerLengthFor(length)
            val start = WS_HEADER_HEADROOM - headerLen
            writeFrameHeaderAt(slot.buf, start, OP_BINARY, length)
            synchronized(out) {
                out.write(slot.buf, start, headerLen + length)
            }
        }

        /** Packs header + payload into [txBuf] so control/audio/unpooled frames also go out in a single socket write. */
        private fun writeCopiedFrame(opcode: Int, payload: ByteArray) {
            val len = payload.size
            val headerLen = headerLengthFor(len)
            val total = headerLen + len
            if (txBuf.size < total) {
                txBuf = ByteArray(maxOf(total, txBuf.size * 2))
            }
            writeFrameHeaderAt(txBuf, 0, opcode, len)
            if (len > 0) System.arraycopy(payload, 0, txBuf, headerLen, len)
            synchronized(out) {
                out.write(txBuf, 0, total)
            }
        }

        private fun writeCloseFrame(payload: ByteArray) {
            val len = payload.size
            val headerLen = headerLengthFor(len)
            val frame = ByteArray(headerLen + len)
            writeFrameHeaderAt(frame, 0, OP_CLOSE, len)
            if (len > 0) System.arraycopy(payload, 0, frame, headerLen, len)
            synchronized(out) {
                out.write(frame, 0, frame.size)
                out.flush()
            }
        }

        fun readLoop(input: DataInputStream): String {
            val mask = ByteArray(4)
            var fragmented: ByteArrayOutputStream? = null
            var inMessage = false
            while (true) {
                val first = input.readUnsignedByte()
                val second = input.readUnsignedByte()
                if (second and 0x80 == 0) throw IOException("client frame is not masked")
                val length = when (val short = second and 0x7F) {
                    126 -> input.readUnsignedShort().toLong()
                    127 -> input.readLong()
                    else -> short.toLong()
                }
                val accumulated = fragmented?.size()?.toLong() ?: 0L
                if (length !in 0..MAX_MESSAGE_BYTES || accumulated + length > MAX_MESSAGE_BYTES) {
                    throw IOException("client message too large")
                }
                input.readFully(mask)
                val lenInt = length.toInt()
                val payload = ByteArray(lenInt)
                input.readFully(payload)
                val m0 = mask[0].toInt()
                val m1 = mask[1].toInt()
                val m2 = mask[2].toInt()
                val m3 = mask[3].toInt()
                var i = 0
                val limit4 = lenInt and 3.inv()
                while (i < limit4) {
                    payload[i] = (payload[i].toInt() xor m0).toByte()
                    payload[i + 1] = (payload[i + 1].toInt() xor m1).toByte()
                    payload[i + 2] = (payload[i + 2].toInt() xor m2).toByte()
                    payload[i + 3] = (payload[i + 3].toInt() xor m3).toByte()
                    i += 4
                }
                while (i < lenInt) {
                    payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                    i++
                }

                when (val opcode = first and 0x0F) {
                    OP_CLOSE -> {
                        // Chrome treats a second close frame as a protocol error and hides the first one's code.
                        if (!synchronized(monitor) { replaced }) runCatching { writeCloseFrame(payload.copyOf(minOf(payload.size, 2))) }
                        return "closed by client"
                    }
                    OP_PING -> offerControlFrame(OP_PONG, payload)
                    OP_PONG -> Unit
                    OP_CONTINUATION, OP_TEXT, OP_BINARY -> {
                        if ((opcode == OP_CONTINUATION) != inMessage) throw IOException("bad fragmentation")
                        val fin = (first and 0x80) != 0
                        if (!inMessage && fin) {
                            // Fast path: 99.99% of frames are unfragmented -> zero extra copy.
                            dispatch(payload)
                        } else {
                            val acc = fragmented ?: ByteArrayOutputStream(maxOf(lenInt * 2, 1024)).also { fragmented = it }
                            acc.write(payload)
                            inMessage = !fin
                            if (fin) {
                                dispatch(acc.toByteArray())
                                fragmented = null
                            }
                        }
                    }
                    else -> throw IOException("unknown opcode $opcode")
                }
            }
        }

        private fun dispatch(message: ByteArray) {
            if (synchronized(lock) { active !== this || deactivated }) return
            when (message.firstOrNull()?.toInt()) {
                '{'.code -> callback.onControlMessage(message)
                WireFormat.TYPE_TOUCH -> callback.onTouchEvent(message)
                else -> log("ignored websocket message of ${message.size} bytes")
            }
        }
    }

    class RequestHead(val method: String, val target: String, val headers: Map<String, String>)

    companion object {
        const val PATH = "/ws"
        /** Must match `WS_CLOSE_REPLACED` in the web client. */
        const val CLOSE_REPLACED = 4001
        private const val CLOSE_TIMEOUT_MS = 1_000L
        /** One second at 60 fps (0.4.1 default). Must match `SHORT_VIDEO_QUEUE_CAPACITY` in native. */
        const val SHORT_VIDEO_QUEUE = 60
        /** Three seconds at 60 fps (`Flag.LONG_QUEUE`). Must match `LONG_VIDEO_QUEUE_CAPACITY` in native. */
        const val LONG_VIDEO_QUEUE = 180
        private const val SEND_BUFFER_BYTES = 64 * 1024
        private const val MAX_POOLED_BUFFER_BYTES = 512 * 1024
        private const val AUDIO_CAPACITY = 32
        private const val CONTROL_CAPACITY = 64
        private const val MAX_MESSAGE_BYTES = 1L shl 20
        private const val IDLE_TIMEOUT_MS = 20_000
        private const val WS_HEADER_HEADROOM = 10
        /** DSCP AF41 (0x22 << 2 = 0x88) maps to Wi-Fi WMM AC_VI (Video) priority. */
        internal const val DSCP_AF41 = 0x88
        private const val OP_CONTINUATION = 0
        private const val OP_TEXT = 1
        private const val OP_BINARY = 2
        private const val OP_CLOSE = 8
        private const val OP_PING = 9
        private const val OP_PONG = 10
        private const val ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private val NON_ALNUM = Regex("[^A-Z0-9]")

        private fun pooledBufferSize(length: Int): Int = ((length + 8191) and 8191.inv()).coerceAtLeast(8192)

        private fun headerLengthFor(size: Int): Int = when {
            size < 126 -> 2
            size <= 0xFFFF -> 4
            else -> 10
        }

        /** Proves that the browser knows the pairing code without sending the code itself. */
        fun authToken(secret: String): String {
            val normalized = secret.trim().uppercase(Locale.ROOT).replace(NON_ALNUM, "")
            return MessageDigest.getInstance("SHA-256")
                .digest("tesmaps-ws-auth-v1|$normalized".toByteArray())
                .joinToString("") { "%02x".format(it) }
        }

        internal fun acceptKey(key: String): String = Base64.getEncoder()
            .encodeToString(MessageDigest.getInstance("SHA-1").digest((key + ACCEPT_GUID).toByteArray()))

        /** Writes a server->client WebSocket frame header into [out] at [offset] and returns its length (2, 4, or 10). */
        internal fun writeFrameHeaderAt(out: ByteArray, offset: Int, opcode: Int, size: Int): Int {
            out[offset] = (0x80 or opcode).toByte()
            return when {
                size < 126 -> {
                    out[offset + 1] = size.toByte()
                    2
                }
                size <= 0xFFFF -> {
                    out[offset + 1] = 126
                    out[offset + 2] = (size shr 8).toByte()
                    out[offset + 3] = size.toByte()
                    4
                }
                else -> {
                    out[offset + 1] = 127
                    out[offset + 2] = 0
                    out[offset + 3] = 0
                    out[offset + 4] = 0
                    out[offset + 5] = 0
                    out[offset + 6] = (size ushr 24).toByte()
                    out[offset + 7] = (size ushr 16).toByte()
                    out[offset + 8] = (size ushr 8).toByte()
                    out[offset + 9] = size.toByte()
                    10
                }
            }
        }

        internal fun frameHeader(opcode: Int, size: Int): ByteArray {
            val tmp = ByteArray(10)
            val len = writeFrameHeaderAt(tmp, 0, opcode, size)
            return tmp.copyOf(len)
        }
    }
}

/**
 * Small frame backlog that never blocks the encoder. After it drops one delta frame, every later delta is
 * undecodable, so it refuses them until the next keyframe. The caller should request that keyframe.
 */
internal class VideoBacklog(private val capacity: Int) {
    private val frames = ArrayDeque<ByteArray>()
    private var waitingForKeyframe = false

    fun offer(frame: ByteArray, isKeyframe: Boolean): Boolean {
        if (isKeyframe) {
            if (frames.size >= capacity || waitingForKeyframe) frames.clear()
            waitingForKeyframe = false
        } else if (waitingForKeyframe || frames.size >= capacity) {
            waitingForKeyframe = true
            return false
        }
        frames.add(frame)
        return true
    }

    fun poll(): ByteArray? = frames.poll()
}
