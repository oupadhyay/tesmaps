package com.tesmaps.net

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

    /**
     * [frames] more video frames have left the phone, or were given up after the queue had accepted them. Every frame
     * that `sendVideo` accepted is reported exactly once while its client is connected, so that the video source can
     * wait for it. Called on a network thread: return quickly.
     */
    fun onVideoDelivered(frames: Int) {}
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
    /** Frames that may wait for the car. Asked for each new connection. */
    private val videoCapacity: () -> Int = { LONG_VIDEO_QUEUE },
    private val token: () -> String?,
) {
    private val lock = Any()
    private var active: Session? = null

    fun sendVideo(frame: ByteArray, isKeyframe: Boolean): Boolean = current()?.offerVideo(frame, isKeyframe) ?: false
    fun sendAudio(frame: ByteArray): Boolean = current()?.offer(frame, isAudio = true) ?: false
    fun sendControl(jsonUtf8: ByteArray): Boolean = current()?.offer(jsonUtf8, isAudio = false) ?: false

    fun disconnect(reason: String) {
        val session = synchronized(lock) { active.also { active = null } } ?: return
        session.close()
        callback.onClientDisconnected(reason)
    }

    private fun current(): Session? = synchronized(lock) { active }

    /** Completes the upgrade on [socket] and serves it until it closes. [raw] is the TCP socket below TLS. */
    internal fun serve(raw: Socket, socket: Socket, input: InputStream, head: RequestHead) {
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
        raw.tcpNoDelay = true
        // What the kernel holds counts as delivered, so it may hold only a few frames.
        raw.sendBufferSize = SEND_BUFFER_BYTES
        // The browser pings every 2 s, so a silent socket is a dead one.
        socket.soTimeout = IDLE_TIMEOUT_MS

        val session = Session(raw, out)
        val previous = synchronized(lock) { active.also { active = session } }
        if (previous != null) {
            previous.closeAsReplaced()
            callback.onClientDisconnected("replaced by new client")
        }
        callback.onClientConnected("${raw.inetAddress.hostAddress}:${raw.port}")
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
        val wasActive = synchronized(lock) { (active === session).also { if (it) active = null } }
        if (wasActive) callback.onClientDisconnected(reason)
    }

    /** True if the `auth` parameter in [target] proves knowledge of the pairing code. */
    internal fun isAuthorized(target: String): Boolean {
        val expected = token() ?: return false
        val given = target.substringAfter('?', "").split('&').firstOrNull { it.startsWith("auth=") }?.drop(5) ?: return false
        return MessageDigest.isEqual(expected.toByteArray(), given.toByteArray())
    }

    private inner class Session(private val raw: Socket, private val out: OutputStream) {
        // Guarded by [monitor].
        private val monitor = Object()
        private val control = ArrayDeque<ByteArray>()
        private val audio = ArrayDeque<ByteArray>()
        private val video = VideoBacklog(videoCapacity())
        private var closed = false
        private var replaced = false
        private val writeBuffer = ByteArray(WRITE_BUFFER_BYTES)

        fun offer(message: ByteArray, isAudio: Boolean): Boolean = synchronized(monitor) {
            val queue = if (isAudio) audio else control
            if (closed || queue.size >= if (isAudio) AUDIO_CAPACITY else CONTROL_CAPACITY) return false
            queue.add(message)
            monitor.notifyAll()
            true
        }

        fun offerVideo(frame: ByteArray, isKeyframe: Boolean): Boolean {
            val evicted: Int
            synchronized(monitor) {
                val before = video.size
                if (closed || !video.offer(frame, isKeyframe)) return false
                evicted = before + 1 - video.size
                monitor.notifyAll()
            }
            if (evicted > 0) reportDelivered(evicted)
            return true
        }

        private fun reportDelivered(frames: Int) {
            // The frames of a replaced client do not count for the new one.
            if (synchronized(lock) { active === this }) callback.onVideoDelivered(frames)
        }

        /** Closes the TCP socket directly: closing TLS could block behind a stalled write. */
        fun close() {
            synchronized(monitor) {
                closed = true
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
                monitor.notifyAll()
            }
            Thread({
                Thread.sleep(CLOSE_TIMEOUT_MS)
                close()
            }, "tesmaps-ws-close").apply { isDaemon = true }.start()
        }

        fun writeLoop() {
            try {
                while (true) {
                    var isVideo = false
                    val message = synchronized(monitor) {
                        var next: ByteArray? = null
                        while (!closed) {
                            next = control.poll() ?: audio.poll()
                            if (next == null) {
                                next = video.poll()
                                isVideo = next != null
                            }
                            if (next != null) break
                            monitor.wait()
                        }
                        next
                    } ?: break
                    writeFrame(OP_BINARY, message)
                    if (isVideo) reportDelivered(1)
                }
                if (synchronized(monitor) { replaced }) {
                    writeFrame(OP_CLOSE, byteArrayOf((CLOSE_REPLACED shr 8).toByte(), CLOSE_REPLACED.toByte()))
                }
            } catch (t: Throwable) {
                log("websocket write ended: ${t.message}")
                close()
            }
        }

        /** Header and payload go out together: a header in a packet and a TLS record of its own costs more than a copy. */
        private fun writeFrame(opcode: Int, payload: ByteArray) = synchronized(writeBuffer) {
            var filled = putFrameHeader(writeBuffer, opcode, payload.size)
            var from = 0
            do {
                val count = minOf(payload.size - from, writeBuffer.size - filled)
                System.arraycopy(payload, from, writeBuffer, filled, count)
                out.write(writeBuffer, 0, filled + count)
                from += count
                filled = 0
            } while (from < payload.size)
        }

        fun readLoop(input: DataInputStream): String {
            var fragments: ByteArray? = null // The message so far, if it comes in parts.
            while (true) {
                val first = input.readUnsignedByte()
                val second = input.readUnsignedByte()
                if (second and 0x80 == 0) throw IOException("client frame is not masked")
                val length = when (val short = second and 0x7F) {
                    126 -> input.readUnsignedShort().toLong()
                    127 -> input.readLong()
                    else -> short.toLong()
                }
                if (length !in 0..MAX_MESSAGE_BYTES || (fragments?.size ?: 0) + length > MAX_MESSAGE_BYTES) {
                    throw IOException("client message too large")
                }
                val mask = input.readInt()
                val payload = ByteArray(length.toInt()).also(input::readFully)
                for (i in payload.indices) payload[i] = (payload[i].toInt() xor (mask ushr (24 - 8 * (i and 3)))).toByte()

                when (val opcode = first and 0x0F) {
                    OP_CLOSE -> {
                        // Chrome treats a second close frame as a protocol error and hides the first one's code.
                        if (!synchronized(monitor) { replaced }) runCatching { writeFrame(OP_CLOSE, payload.copyOf(minOf(payload.size, 2))) }
                        return "closed by client"
                    }
                    OP_PING -> writeFrame(OP_PONG, payload)
                    OP_PONG -> Unit
                    OP_CONTINUATION, OP_TEXT, OP_BINARY -> {
                        if ((opcode == OP_CONTINUATION) != (fragments != null)) throw IOException("bad fragmentation")
                        val message = fragments?.plus(payload) ?: payload
                        val isLast = first and 0x80 != 0
                        fragments = if (isLast) null else message
                        if (isLast) dispatch(message)
                    }
                    else -> throw IOException("unknown opcode $opcode")
                }
            }
        }

        private fun dispatch(message: ByteArray) {
            if (synchronized(lock) { active !== this }) return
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
        /** Three seconds at 60 fps. Must match `VIDEO_QUEUE_CAPACITY` in the native library, which explains it. */
        const val LONG_VIDEO_QUEUE = 180
        /** Must match `SHORT_VIDEO_QUEUE_CAPACITY` in the native library. */
        const val SHORT_VIDEO_QUEUE = 60
        private const val AUDIO_CAPACITY = 32
        private const val CONTROL_CAPACITY = 64
        private const val MAX_MESSAGE_BYTES = 1L shl 20
        private const val IDLE_TIMEOUT_MS = 20_000
        /** Room for most frames in one write. */
        private const val WRITE_BUFFER_BYTES = 64 * 1024
        /** Four frames or so. Linux doubles it, which is enough for 13 Mbit/s at a round trip of 60 ms. */
        private const val SEND_BUFFER_BYTES = 64 * 1024
        private const val OP_CONTINUATION = 0
        private const val OP_TEXT = 1
        private const val OP_BINARY = 2
        private const val OP_CLOSE = 8
        private const val OP_PING = 9
        private const val OP_PONG = 10
        private const val ACCEPT_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

        /** Proves that the browser knows the pairing code without sending the code itself. */
        fun authToken(secret: String): String {
            val normalized = secret.trim().uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9]"), "")
            return MessageDigest.getInstance("SHA-256")
                .digest("tesmaps-ws-auth-v1|$normalized".toByteArray())
                .joinToString("") { "%02x".format(it) }
        }

        internal fun acceptKey(key: String): String = Base64.getEncoder()
            .encodeToString(MessageDigest.getInstance("SHA-1").digest((key + ACCEPT_GUID).toByteArray()))

        /** Writes the header of an unmasked frame of [size] bytes to the start of [target] and returns its length. */
        private fun putFrameHeader(target: ByteArray, opcode: Int, size: Int): Int {
            target[0] = (0x80 or opcode).toByte()
            if (size < 126) {
                target[1] = size.toByte()
                return 2
            }
            val lengthBytes = if (size <= 0xFFFF) 2 else 8
            target[1] = if (lengthBytes == 2) 126 else 127
            for (i in 0 until lengthBytes) target[2 + i] = (size.toLong() ushr (8 * (lengthBytes - 1 - i))).toByte()
            return 2 + lengthBytes
        }
    }
}

/**
 * Small frame backlog that never blocks the encoder, with the same rule as `VideoQueue` in the native library. After
 * it refuses one delta frame, every later delta is undecodable, so it refuses them until the next keyframe. The caller
 * should request that keyframe. A keyframe always gets in: it evicts the deltas if there is no room or if they are
 * stale, but not an earlier keyframe, unless there are only keyframes.
 */
internal class VideoBacklog(private val capacity: Int) {
    private class Frame(val data: ByteArray, val isKeyframe: Boolean)

    private val frames = ArrayDeque<Frame>()
    private var waitingForKeyframe = false

    val size: Int get() = frames.size

    fun offer(data: ByteArray, isKeyframe: Boolean): Boolean {
        val full = frames.size >= capacity
        if (isKeyframe) {
            if (full || waitingForKeyframe) frames.removeIf { !it.isKeyframe }
            if (frames.size >= capacity) frames.poll()
            waitingForKeyframe = false
        } else if (full || waitingForKeyframe) {
            waitingForKeyframe = true
            return false
        }
        frames.add(Frame(data, isKeyframe))
        return true
    }

    fun poll(): ByteArray? = frames.poll()?.data
}
