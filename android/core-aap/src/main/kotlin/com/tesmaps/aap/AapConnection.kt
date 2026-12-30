package com.tesmaps.aap

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status

/**
 * One message: [HEADROOM] free bytes, the id, then the payload. The free bytes are there so that a video message
 * becomes a wire frame in place, see [AapSession].
 */
internal class AapMessage(val channel: Int, val data: ByteArray) {
    val id: Int get() = ((data[HEADROOM].toInt() and 0xFF) shl 8) or (data[HEADROOM + 1].toInt() and 0xFF)

    /** A copy of the payload. The video path reads [data] instead. */
    val body: ByteArray get() = data.copyOfRange(PAYLOAD, data.size)

    companion object {
        /** A video message has 10 bytes before its picture (id, timestamp); a wire frame has 16. */
        const val HEADROOM = 6
        const val PAYLOAD = HEADROOM + 2
    }
}

/**
 * AAP framing and the TLS layer inside it. TLS records travel as AAP frames, so this drives an [SSLEngine]
 * over byte arrays instead of using an SSL socket. One thread reads; any thread may send.
 *
 * Frame: channel u8, flags u8, body length u16 BE, total message length u32 BE on a first fragment only, body.
 * Message: id u16 BE, then the payload.
 */
internal class AapConnection(
    private val engine: SSLEngine,
    private val input: InputStream,
    private val output: OutputStream,
    /** Runs after each read that brought data, before anything is done with it. */
    private val afterRead: () -> Unit = {},
) {
    /** Bytes from the socket, from [netStart] to [netEnd]. Larger than any frame. */
    private val net = ByteArray(NET_BUFFER_BYTES)
    private val netView = ByteBuffer.wrap(net)
    private var netStart = 0
    private var netEnd = 0

    /** TLS bytes that did not make a whole record yet. Android Auto puts one record in each frame, so mostly empty. */
    private var pending = ByteBuffer.allocate(64 * 1024).apply { flip() }

    /** One record in plain text, for the cases where it cannot go to its final place at once. */
    private val record = ByteBuffer.allocate(maxOf(engine.session.applicationBufferSize, 32 * 1024))

    /** A message in one frame: its size is known only after decryption, so it takes a detour through this. */
    private val whole = Assembly(32 * 1024)

    /** Messages in several frames, by channel. */
    private val partial = arrayOfNulls<Assembly>(256)

    /** Asked once: on Android's TLS library the question costs more than encrypting an acknowledgement. */
    private val recordRoom = maxOf(engine.session.packetBufferSize, MAX_RECORD_BYTES)

    private val sendLock = Any()
    private var out = ByteBuffer.allocate(64 * 1024) // Guarded by sendLock.

    fun sendPlain(id: Int, body: ByteArray) = synchronized(sendLock) {
        val message = message(id, body)
        out.clear()
        reserve(message.size + FRAME_HEADER_BYTES)
        out.put(CONTROL_CHANNEL.toByte()).put((FLAG_FIRST or FLAG_LAST).toByte())
        out.putShort(frameLength(message.size)).put(message)
        flush()
    }

    /** [control] marks a control message (channel open) that is sent on a service channel. */
    fun send(channel: Int, id: Int, body: ByteArray, control: Boolean = false) = send(channel, message(id, body), control)

    /** Sends a [message] made by [Companion.message], in one write. */
    fun send(channel: Int, message: ByteArray, control: Boolean = false) = synchronized(sendLock) {
        out.clear()
        val source = ByteBuffer.wrap(message)
        do {
            val first = source.position() == 0
            val end = minOf(source.position() + MAX_FRAGMENT, message.size)
            var flags = FLAG_ENCRYPTED
            if (first) flags = flags or FLAG_FIRST
            if (end == message.size) flags = flags or FLAG_LAST
            if (control) flags = flags or FLAG_CONTROL
            reserve(FIRST_FRAME_HEADER_BYTES)
            out.put(channel.toByte()).put(flags.toByte())
            val lengthAt = out.position()
            out.putShort(0)
            if (first && end < message.size) out.putInt(message.size)
            val bodyAt = out.position()
            source.limit(end)
            encrypt(source)
            out.putShort(lengthAt, frameLength(out.position() - bodyAt))
        } while (end < message.size)
        flush()
    }

    /** Reads one complete message. */
    fun receive(): AapMessage {
        while (true) {
            fill(FRAME_HEADER_BYTES)
            val flags = net[netStart + 1].toInt()
            val opensMessage = flags and (FLAG_FIRST or FLAG_LAST) == FLAG_FIRST
            val headerBytes = if (opensMessage) FIRST_FRAME_HEADER_BYTES else FRAME_HEADER_BYTES
            val length = netView.getShort(netStart + 2).toInt() and 0xFFFF
            fill(headerBytes + length)
            val channel = net[netStart].toInt() and 0xFF
            val total = if (opensMessage) netView.getInt(netStart + FRAME_HEADER_BYTES) else 0
            if (total !in 0..MAX_MESSAGE) throw IOException("message too large")
            val bodyAt = netStart + headerBytes
            netStart = bodyAt + length

            val first = flags and FLAG_FIRST != 0
            val last = flags and FLAG_LAST != 0
            val target = when {
                first && last -> whole.apply { clear() }
                first -> Assembly(total).also { partial[channel] = it }
                else -> partial[channel] ?: throw IOException("fragment without a start on channel $channel")
            }
            if (flags and FLAG_ENCRYPTED != 0) decrypt(bodyAt, length, target) else target.append(net, bodyAt, length)
            if (last) {
                partial[channel] = null
                if (target.size < 2) throw IOException("message without an id")
                return AapMessage(channel, target.toArray())
            }
        }
    }

    /** Runs the TLS handshake inside plain [AapId.ENCAPSULATED_SSL] messages. */
    fun handshake() {
        engine.beginHandshake()
        while (true) {
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_WRAP -> sendPlain(AapId.ENCAPSULATED_SSL, wrapHandshake())
                HandshakeStatus.NEED_TASK -> while (true) (engine.delegatedTask ?: break).run()
                HandshakeStatus.FINISHED, HandshakeStatus.NOT_HANDSHAKING -> return
                else -> {
                    // Records left over from the previous message come first.
                    record.clear()
                    if (unwrap(pending, record) == Status.BUFFER_UNDERFLOW) {
                        val message = receive()
                        if (message.id != AapId.ENCAPSULATED_SSL) throw IOException("expected TLS data, got message ${message.id}")
                        keepPending(message.data, AapMessage.PAYLOAD, message.data.size - AapMessage.PAYLOAD)
                    }
                }
            }
        }
    }

    /** Waits until [count] bytes from [netStart] on are in [net]. */
    private fun fill(count: Int) {
        if (netStart == netEnd) {
            netStart = 0
            netEnd = 0
        }
        if (netStart + count > net.size) {
            System.arraycopy(net, netStart, net, 0, netEnd - netStart)
            netEnd -= netStart
            netStart = 0
        }
        while (netEnd - netStart < count) {
            val read = input.read(net, netEnd, net.size - netEnd)
            if (read < 0) throw EOFException()
            afterRead()
            netEnd += read
        }
    }

    /** Decrypts [length] bytes of [net] straight into [target]. */
    private fun decrypt(at: Int, length: Int, target: Assembly) {
        val source = if (pending.hasRemaining()) {
            keepPending(net, at, length)
            pending
        } else {
            netView.limit(at + length).position(at)
        }
        while (source.hasRemaining()) {
            val before = source.position()
            val status = unwrap(source, target.buffer)
            if (status == Status.BUFFER_UNDERFLOW) break
            if (status == Status.OK && source.position() == before) throw IOException("TLS makes no progress")
            if (status == Status.BUFFER_OVERFLOW) {
                // The engine wants more room than the record needs. Part of it may already be in the target.
                record.clear()
                if (unwrap(source, record) == Status.BUFFER_OVERFLOW) throw IOException("TLS record too large")
                target.append(record.array(), 0, record.position())
            }
        }
        if (source === netView) {
            if (source.hasRemaining()) keepPending(net, source.position(), source.remaining())
            source.clear()
        }
    }

    private fun unwrap(source: ByteBuffer, target: ByteBuffer): Status {
        val status = engine.unwrap(source, target).status
        if (status == Status.CLOSED) throw IOException("TLS closed by the phone")
        return status
    }

    private fun keepPending(data: ByteArray, offset: Int, length: Int) {
        pending.compact()
        if (pending.remaining() < length) {
            pending.flip()
            pending = ByteBuffer.allocate(pending.remaining() + length + 64 * 1024).put(pending)
        }
        pending.put(data, offset, length).flip()
    }

    private fun wrapHandshake(): ByteArray = synchronized(sendLock) {
        out.clear()
        encrypt(ByteBuffer.allocate(0))
        out.array().copyOf(out.position())
    }

    /** Adds [source] to [out] as TLS records. An empty source still lets the engine send what it has to. */
    private fun encrypt(source: ByteBuffer) {
        do {
            reserve(recordRoom)
            val result = engine.wrap(source, out)
            if (result.status != Status.OK) throw IOException("TLS wrap: ${result.status}")
        } while (source.hasRemaining())
    }

    private fun reserve(count: Int) {
        if (out.remaining() >= count) return
        out.flip()
        out = ByteBuffer.allocate(maxOf(out.capacity() * 2, out.limit() + count)).put(out)
    }

    private fun flush() {
        output.write(out.array(), 0, out.position())
        output.flush()
    }

    private fun frameLength(size: Int): Short {
        if (size > 0xFFFF) throw IOException("frame too large")
        return size.toShort()
    }

    /** A message in the making, with room for the data that [AapMessage] keeps free. */
    private class Assembly(expectedSize: Int) {
        var buffer: ByteBuffer = ByteBuffer.allocate(AapMessage.HEADROOM + expectedSize).position(AapMessage.HEADROOM)
            private set
        val size: Int get() = buffer.position() - AapMessage.HEADROOM

        fun clear() {
            buffer.clear().position(AapMessage.HEADROOM)
        }

        fun append(data: ByteArray, offset: Int, length: Int) {
            if (size + length > MAX_MESSAGE) throw IOException("message too large")
            if (buffer.remaining() < length) {
                buffer.flip()
                buffer = ByteBuffer.allocate(maxOf(buffer.capacity() * 2, buffer.limit() + length)).put(buffer)
            }
            buffer.put(data, offset, length)
        }

        /** Hands out the array itself if the message fills it, which is the normal case for several fragments. */
        fun toArray(): ByteArray = buffer.array().let { if (it.size == buffer.position()) it else it.copyOf(buffer.position()) }
    }

    companion object {
        const val CONTROL_CHANNEL = 0
        private const val FLAG_FIRST = 0x01
        private const val FLAG_LAST = 0x02
        private const val FLAG_CONTROL = 0x04
        private const val FLAG_ENCRYPTED = 0x08
        private const val FRAME_HEADER_BYTES = 4
        private const val FIRST_FRAME_HEADER_BYTES = 8
        private const val NET_BUFFER_BYTES = 128 * 1024
        /** The largest record that TLS 1.2 allows. */
        private const val MAX_RECORD_BYTES = 5 + 0x4000 + 2048
        private const val MAX_FRAGMENT = 0x4000
        private const val MAX_MESSAGE = 8 * 1024 * 1024

        fun u16(value: Int): ByteArray = byteArrayOf((value ushr 8).toByte(), value.toByte())

        fun message(id: Int, body: ByteArray): ByteArray = u16(id) + body
    }
}
