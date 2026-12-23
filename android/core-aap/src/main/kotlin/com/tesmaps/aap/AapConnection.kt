package com.tesmaps.aap

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status

internal class AapMessage(val channel: Int, val id: Int, val body: ByteArray)

/**
 * AAP framing and the TLS layer inside it. TLS records travel as AAP frames, so this drives an [SSLEngine]
 * over byte arrays instead of using an SSL socket. One thread reads; any thread may send.
 *
 * Frame: channel u8, flags u8, body length u16 BE, total message length u32 BE on a first fragment only, body.
 * Message: id u16 BE, then the payload.
 */
internal class AapConnection(
    private val engine: SSLEngine,
    input: InputStream,
    private val output: OutputStream,
) {
    private val input = DataInputStream(input.buffered(64 * 1024))
    private val sendLock = Any()
    private val partial = HashMap<Int, ByteArrayOutputStream>()
    private var encrypted = ByteBuffer.allocate(64 * 1024).apply { flip() }
    private var plain = ByteBuffer.allocate(engine.session.applicationBufferSize)

    fun sendPlain(id: Int, body: ByteArray) = synchronized(sendLock) {
        writeFrame(CONTROL_CHANNEL, FLAG_FIRST or FLAG_LAST, u16(id) + body, null)
        output.flush()
    }

    /** [control] marks a control message (channel open) that is sent on a service channel. */
    fun send(channel: Int, id: Int, body: ByteArray, control: Boolean = false) = synchronized(sendLock) {
        val message = u16(id) + body
        var at = 0
        do {
            val end = minOf(at + MAX_FRAGMENT, message.size)
            var flags = FLAG_ENCRYPTED
            if (at == 0) flags = flags or FLAG_FIRST
            if (end == message.size) flags = flags or FLAG_LAST
            if (control) flags = flags or FLAG_CONTROL
            val total = message.size.takeIf { at == 0 && end < message.size }
            writeFrame(channel, flags, encrypt(message, at, end - at), total)
            at = end
        } while (at < message.size)
        output.flush()
    }

    /** Reads one complete message. */
    fun receive(): AapMessage {
        while (true) {
            val frame = readFrame()
            val data = if (frame.flags and FLAG_ENCRYPTED != 0) decrypt(frame.body) else frame.body
            val first = frame.flags and FLAG_FIRST != 0
            val last = frame.flags and FLAG_LAST != 0
            if (first && last) return message(frame.channel, data)
            val buffer = if (first) {
                ByteArrayOutputStream(frame.total).also { partial[frame.channel] = it }
            } else {
                partial[frame.channel] ?: throw IOException("fragment without a start on channel ${frame.channel}")
            }
            if (buffer.size() + data.size > MAX_MESSAGE) throw IOException("message too large")
            buffer.write(data)
            if (last) {
                partial.remove(frame.channel)
                return message(frame.channel, buffer.toByteArray())
            }
        }
    }

    /** Runs the TLS handshake inside plain [AapId.ENCAPSULATED_SSL] messages. */
    fun handshake() {
        engine.beginHandshake()
        while (true) {
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_WRAP -> sendPlain(AapId.ENCAPSULATED_SSL, encrypt(ByteArray(0), 0, 0))
                HandshakeStatus.NEED_TASK -> while (true) (engine.delegatedTask ?: break).run()
                HandshakeStatus.FINISHED, HandshakeStatus.NOT_HANDSHAKING -> return
                else -> {
                    // Records left over from the previous message come first.
                    if (unwrapOnce() == Status.BUFFER_UNDERFLOW) {
                        val message = receive()
                        if (message.id != AapId.ENCAPSULATED_SSL) throw IOException("expected TLS data, got message ${message.id}")
                        appendEncrypted(message.body)
                    }
                }
            }
        }
    }

    private fun message(channel: Int, data: ByteArray): AapMessage {
        if (data.size < 2) throw IOException("message without an id")
        return AapMessage(channel, ((data[0].toInt() and 0xFF) shl 8) or (data[1].toInt() and 0xFF), data.copyOfRange(2, data.size))
    }

    private class Frame(val channel: Int, val flags: Int, val total: Int, val body: ByteArray)

    private fun readFrame(): Frame {
        val channel = input.readUnsignedByte()
        val flags = input.readUnsignedByte()
        val length = input.readUnsignedShort()
        val total = if (flags and (FLAG_FIRST or FLAG_LAST) == FLAG_FIRST) input.readInt() else 0
        if (total !in 0..MAX_MESSAGE) throw IOException("message too large")
        return Frame(channel, flags, total, ByteArray(length).also(input::readFully))
    }

    private fun writeFrame(channel: Int, flags: Int, body: ByteArray, total: Int?) {
        if (body.size > 0xFFFF) throw IOException("frame too large")
        output.write(byteArrayOf(channel.toByte(), flags.toByte()) + u16(body.size))
        if (total != null) output.write(u16(total ushr 16) + u16(total and 0xFFFF))
        output.write(body)
    }

    private fun encrypt(data: ByteArray, offset: Int, length: Int): ByteArray {
        val source = ByteBuffer.wrap(data, offset, length)
        val out = ByteArrayOutputStream()
        val target = ByteBuffer.allocate(engine.session.packetBufferSize)
        do {
            target.clear()
            val result = engine.wrap(source, target)
            if (result.status != Status.OK) throw IOException("TLS wrap: ${result.status}")
            out.write(target.array(), 0, target.position())
        } while (source.hasRemaining())
        return out.toByteArray()
    }

    private fun appendEncrypted(data: ByteArray) {
        encrypted.compact()
        if (encrypted.remaining() < data.size) {
            encrypted.flip()
            encrypted = ByteBuffer.allocate(encrypted.remaining() + data.size + 64 * 1024).put(encrypted)
        }
        encrypted.put(data).flip()
    }

    private fun unwrapOnce(): Status {
        while (true) {
            val result = engine.unwrap(encrypted, plain)
            if (result.status == Status.CLOSED) throw IOException("TLS closed by the phone")
            if (result.status != Status.BUFFER_OVERFLOW) return result.status
            plain.flip()
            plain = ByteBuffer.allocate(plain.capacity() + engine.session.applicationBufferSize).put(plain)
        }
    }

    private fun decrypt(body: ByteArray): ByteArray {
        appendEncrypted(body)
        plain.clear()
        while (encrypted.hasRemaining() && unwrapOnce() == Status.OK) Unit
        return plain.array().copyOf(plain.position())
    }

    companion object {
        const val CONTROL_CHANNEL = 0
        private const val FLAG_FIRST = 0x01
        private const val FLAG_LAST = 0x02
        private const val FLAG_CONTROL = 0x04
        private const val FLAG_ENCRYPTED = 0x08
        private const val MAX_FRAGMENT = 0x4000
        private const val MAX_MESSAGE = 8 * 1024 * 1024

        fun u16(value: Int): ByteArray = byteArrayOf((value ushr 8).toByte(), value.toByte())
    }
}
