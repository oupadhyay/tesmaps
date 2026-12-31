package com.tesmaps.aap

import com.tesmaps.net.WireFormat
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLEngineResult.HandshakeStatus
import javax.net.ssl.SSLEngineResult.Status

internal class AapMessage(val channel: Int, val id: Int, val body: ByteArray)

/**
 * Reusable zero-copy view over a channel's decrypted reassembly buffer.
 * Valid only until the next [AapConnection.receiveInto] / [AapConnection.receive] call on the same connection.
 * [bodyOffset] is guaranteed to be at least [WireFormat.VIDEO_HEADER_SIZE] + 2 so downstream callers
 * have >= 16 bytes of writable headroom directly before the body (and >= 26 bytes before MEDIA_DATA payloads).
 */
internal class ReusableAapMessage {
    var channel: Int = 0
    var id: Int = 0
    var buffer: ByteArray = EMPTY_BYTES
    var bodyOffset: Int = 0
    var bodyLength: Int = 0

    fun copyBody(): ByteArray =
        if (bodyLength == 0) EMPTY_BYTES else buffer.copyOfRange(bodyOffset, bodyOffset + bodyLength)

    private companion object {
        val EMPTY_BYTES = ByteArray(0)
    }
}

/**
 * AAP framing and the TLS layer inside it. TLS records travel as AAP frames, so this drives an [SSLEngine]
 * over reusable byte buffers instead of using an SSL socket. One thread reads; any thread may send.
 *
 * Frame: channel u8, flags u8, body length u16 BE, total message length u32 BE on a first fragment only, body.
 * Message: id u16 BE, then the payload.
 */
internal class AapConnection(
    private val engine: SSLEngine,
    private val rawInput: InputStream,
    private val rawOutput: OutputStream,
    /** Runs after each read that brought > 0 bytes, before anything is done with it. */
    private val afterRead: () -> Unit = {},
) {
    internal val sendLock = Any()

    // Receive-thread state (single reader thread, zero per-frame allocations, direct rxBuf -> SSLEngine.unwrap).
    private val channels = arrayOfNulls<ChannelBuffer>(256)
    private var rxBuf = ByteArray(256 * 1024)
    private var rxView = ByteBuffer.wrap(rxBuf)
    private var rxPos = 0
    private var rxEnd = 0
    private var splitEncryptedBuf = ByteArray(64 * 1024)
    private var splitEncrypted = ByteBuffer.wrap(splitEncryptedBuf).apply { limit(0) }
    private val scratchMessage = ReusableAapMessage()
    private var cachedAppBufSize = engine.session.applicationBufferSize.coerceAtLeast(16 * 1024)

    // Send-thread state (guarded by sendLock, zero per-send allocations; SSLEngine wraps directly into txBuf).
    private var cachedPacketBufSize = engine.session.packetBufferSize.coerceAtLeast(16 * 1024 + 256)
    private val sendStagingBuf = ByteArray(MAX_FRAGMENT)
    private val sendStagingView = ByteBuffer.wrap(sendStagingBuf)
    private var txBuf = ByteArray(128 * 1024)
    private var txView = ByteBuffer.wrap(txBuf)
    private var txPos = 0
    private val plainHeaderBuf = ByteArray(6) // 4B AAP header + 2B message id

    private class ChannelBuffer(initialCapacity: Int) {
        var data: ByteArray = ByteArray(initialCapacity)
        var view: ByteBuffer = ByteBuffer.wrap(data)
        var size: Int = 0
        var active: Boolean = false

        fun ensureWritable(needed: Int) {
            val required = PLAINTEXT_HEADROOM + size + needed
            if (required <= data.size) return
            var newCap = data.size.coerceAtLeast(4096)
            while (newCap < required) {
                newCap = maxOf(newCap * 2, required)
            }
            data = data.copyOf(newCap)
            view = ByteBuffer.wrap(data)
        }
    }

    fun sendPlain(id: Int, body: ByteArray) = sendPlain(id, body, 0, body.size)

    fun sendPlain(id: Int, body: ByteArray, offset: Int, length: Int) = synchronized(sendLock) {
        sendPlainLocked(id, body, offset, length)
        flushTxLocked()
        rawOutput.flush()
    }

    /** [control] marks a control message (channel open) that is sent on a service channel. */
    fun send(channel: Int, id: Int, body: ByteArray, control: Boolean = false) =
        send(channel, id, body, 0, body.size, control)

    /** Zero-allocation slice send; writes all fragments directly into txBuf and flushes once. */
    fun send(
        channel: Int,
        id: Int,
        body: ByteArray,
        offset: Int,
        length: Int,
        control: Boolean = false,
    ) = synchronized(sendLock) {
        sendEncryptedLocked(channel, id, body, offset, length, control)
        flushTxLocked()
        rawOutput.flush()
    }

    /**
     * Encrypts and buffers a complete AAP message without flushing the underlying stream.
     * Callers MUST follow a sequence of [sendNoFlush] calls with [flush].
     */
    fun sendNoFlush(
        channel: Int,
        id: Int,
        body: ByteArray,
        offset: Int,
        length: Int,
        control: Boolean = false,
    ) = synchronized(sendLock) {
        sendEncryptedLocked(channel, id, body, offset, length, control)
    }

    fun flush() = synchronized(sendLock) {
        flushTxLocked()
        rawOutput.flush()
    }

    /** Caller MUST hold [sendLock]. Encrypts and appends one message into txBuf without flushing. */
    internal fun sendNoFlushLocked(
        channel: Int,
        id: Int,
        body: ByteArray,
        offset: Int,
        length: Int,
        control: Boolean = false,
    ) {
        sendEncryptedLocked(channel, id, body, offset, length, control)
    }

    /** Caller MUST hold [sendLock]. Flushes txBuf to the underlying output stream. */
    internal fun flushLocked() {
        flushTxLocked()
        rawOutput.flush()
    }

    /** Reads one complete message into [out] without allocating in steady state. */
    fun receiveInto(out: ReusableAapMessage) {
        while (true) {
            ensureRxBytes(4)
            val p0 = rxPos
            val channel = rxBuf[p0].toInt() and 0xFF
            val flags = rxBuf[p0 + 1].toInt() and 0xFF
            val length = ((rxBuf[p0 + 2].toInt() and 0xFF) shl 8) or (rxBuf[p0 + 3].toInt() and 0xFF)
            rxPos = p0 + 4

            val first = (flags and FLAG_FIRST) != 0
            val last = (flags and FLAG_LAST) != 0
            val total = if (first && !last) {
                ensureRxBytes(4)
                val t0 = rxPos
                val v = ((rxBuf[t0].toInt() and 0xFF) shl 24) or
                    ((rxBuf[t0 + 1].toInt() and 0xFF) shl 16) or
                    ((rxBuf[t0 + 2].toInt() and 0xFF) shl 8) or
                    (rxBuf[t0 + 3].toInt() and 0xFF)
                rxPos = t0 + 4
                v
            } else {
                0
            }
            if (total !in 0..MAX_MESSAGE) throw IOException("message too large")

            val buf = channelBuffer(channel)
            if (first) {
                buf.size = 0
                buf.active = !last
                if (!last && total > 0) {
                    buf.ensureWritable(minOf(total, PREALLOC_CAP) + cachedAppBufSize)
                }
            } else if (!buf.active) {
                throw IOException("fragment without a start on channel $channel")
            }

            if ((flags and FLAG_ENCRYPTED) != 0) {
                ensureRxBytes(length)
                val bodyStart = rxPos
                rxPos = bodyStart + length
                if (!splitEncrypted.hasRemaining()) {
                    // Direct decrypt straight from rxBuf into ChannelBuffer with zero intermediate copy.
                    rxView.limit(bodyStart + length)
                    rxView.position(bodyStart)
                    unwrapFrom(rxView, buf)
                    if (rxView.hasRemaining()) {
                        appendSplitEncrypted(rxBuf, rxView.position(), rxView.remaining())
                    }
                } else {
                    appendSplitEncrypted(rxBuf, bodyStart, length)
                    unwrapFrom(splitEncrypted, buf)
                }
                if (rxPos == rxEnd) {
                    rxPos = 0
                    rxEnd = 0
                }
            } else {
                if (buf.size + length > MAX_MESSAGE) throw IOException("message too large")
                buf.ensureWritable(length)
                if (length > 0) {
                    ensureRxBytes(length)
                    System.arraycopy(rxBuf, rxPos, buf.data, PLAINTEXT_HEADROOM + buf.size, length)
                    rxPos += length
                    buf.size += length
                    if (rxPos == rxEnd) {
                        rxPos = 0
                        rxEnd = 0
                    }
                }
            }

            if (last) {
                buf.active = false
                if (buf.size < 2) throw IOException("message without an id")
                val data = buf.data
                out.channel = channel
                out.id = ((data[PLAINTEXT_HEADROOM].toInt() and 0xFF) shl 8) or
                    (data[PLAINTEXT_HEADROOM + 1].toInt() and 0xFF)
                out.buffer = data
                out.bodyOffset = PLAINTEXT_HEADROOM + 2
                out.bodyLength = buf.size - 2
                return
            }
        }
    }

    /** Reads one complete message into a newly allocated [AapMessage] body (preserved for tests/handshake). */
    fun receive(): AapMessage {
        receiveInto(scratchMessage)
        return AapMessage(scratchMessage.channel, scratchMessage.id, scratchMessage.copyBody())
    }

    /** Runs the TLS handshake inside plain [AapId.ENCAPSULATED_SSL] messages. */
    fun handshake() {
        var handshakePlain = ByteBuffer.allocate(engine.session.applicationBufferSize.coerceAtLeast(16 * 1024))
        engine.beginHandshake()
        while (true) {
            when (engine.handshakeStatus) {
                HandshakeStatus.NEED_WRAP -> synchronized(sendLock) {
                    flushTxLocked()
                    ensureTxCapacityLocked(6 + cachedPacketBufSize)
                    txView.limit(txBuf.size)
                    txView.position(6)
                    while (true) {
                        val result = engine.wrap(EMPTY_BUFFER, txView)
                        if (result.status == Status.BUFFER_OVERFLOW) {
                            val refreshed = engine.session.packetBufferSize
                            if (refreshed > cachedPacketBufSize) cachedPacketBufSize = refreshed
                            growTxBufLocked(txView.position() + cachedPacketBufSize * 2)
                            continue
                        }
                        if (result.status != Status.OK) throw IOException("TLS wrap: ${result.status}")
                        break
                    }
                    val cipherLen = txView.position() - 6
                    val frameBodyLen = 2 + cipherLen
                    if (frameBodyLen > 0xFFFF) throw IOException("frame too large")
                    txBuf[0] = CONTROL_CHANNEL.toByte()
                    txBuf[1] = (FLAG_FIRST or FLAG_LAST).toByte()
                    txBuf[2] = (frameBodyLen ushr 8).toByte()
                    txBuf[3] = frameBodyLen.toByte()
                    txBuf[4] = (AapId.ENCAPSULATED_SSL ushr 8).toByte()
                    txBuf[5] = AapId.ENCAPSULATED_SSL.toByte()
                    txPos = 6 + cipherLen
                    flushTxLocked()
                    rawOutput.flush()
                }
                HandshakeStatus.NEED_TASK -> while (true) (engine.delegatedTask ?: break).run()
                HandshakeStatus.FINISHED, HandshakeStatus.NOT_HANDSHAKING -> {
                    cachedAppBufSize = engine.session.applicationBufferSize.coerceAtLeast(16 * 1024)
                    synchronized(sendLock) {
                        cachedPacketBufSize = engine.session.packetBufferSize.coerceAtLeast(16 * 1024 + 256)
                    }
                    return
                }
                else -> {
                    // Records left over from the previous message come first.
                    handshakePlain.clear()
                    var status: Status
                    while (true) {
                        val result = engine.unwrap(splitEncrypted, handshakePlain)
                        if (result.status == Status.CLOSED) throw IOException("TLS closed by the phone")
                        if (result.status != Status.BUFFER_OVERFLOW) {
                            status = result.status
                            break
                        }
                        handshakePlain = ByteBuffer.allocate(
                            handshakePlain.capacity() + engine.session.applicationBufferSize.coerceAtLeast(16 * 1024)
                        )
                    }
                    if (status == Status.BUFFER_UNDERFLOW) {
                        receiveInto(scratchMessage)
                        if (scratchMessage.id != AapId.ENCAPSULATED_SSL) {
                            throw IOException("expected TLS data, got message ${scratchMessage.id}")
                        }
                        appendSplitEncrypted(scratchMessage.buffer, scratchMessage.bodyOffset, scratchMessage.bodyLength)
                    }
                }
            }
        }
    }

    private fun channelBuffer(channel: Int): ChannelBuffer {
        var buf = channels[channel]
        if (buf == null) {
            val initialCap = if (channel == AapChannel.VIDEO) 96 * 1024 else 4096
            buf = ChannelBuffer(initialCap)
            channels[channel] = buf
        }
        return buf
    }

    private fun ensureRxBytes(needed: Int) {
        if (rxEnd - rxPos >= needed) return
        val remaining = rxEnd - rxPos
        if (remaining > 0 && rxPos > 0) {
            System.arraycopy(rxBuf, rxPos, rxBuf, 0, remaining)
        }
        rxPos = 0
        rxEnd = remaining
        if (rxBuf.size < needed) {
            var newCap = rxBuf.size
            while (newCap < needed) newCap = maxOf(newCap * 2, needed)
            rxBuf = rxBuf.copyOf(newCap)
            rxView = ByteBuffer.wrap(rxBuf)
        }
        while (rxEnd < needed) {
            val read = rawInput.read(rxBuf, rxEnd, rxBuf.size - rxEnd)
            if (read < 0) throw EOFException()
            if (read > 0) afterRead()
            rxEnd += read
        }
    }

    private fun appendSplitEncrypted(data: ByteArray, offset: Int, length: Int) {
        val leftover = splitEncrypted.remaining()
        if (leftover == 0) {
            splitEncrypted.clear()
        } else {
            splitEncrypted.compact()
        }
        val needed = leftover + length
        if (splitEncryptedBuf.size < needed) {
            var newCap = splitEncryptedBuf.size.coerceAtLeast(64 * 1024)
            while (newCap < needed) newCap = maxOf(newCap * 2, needed)
            val grown = ByteArray(newCap)
            if (leftover > 0) System.arraycopy(splitEncryptedBuf, 0, grown, 0, leftover)
            splitEncryptedBuf = grown
            splitEncrypted = ByteBuffer.wrap(splitEncryptedBuf)
        }
        if (length > 0) {
            System.arraycopy(data, offset, splitEncryptedBuf, leftover, length)
        }
        splitEncrypted.limit(needed)
        splitEncrypted.position(0)
    }

    private fun unwrapFrom(src: ByteBuffer, buf: ChannelBuffer) {
        while (src.hasRemaining()) {
            buf.ensureWritable(cachedAppBufSize)
            val writeStart = PLAINTEXT_HEADROOM + buf.size
            buf.view.limit(buf.data.size)
            buf.view.position(writeStart)
            val result = engine.unwrap(src, buf.view)
            val produced = buf.view.position() - writeStart
            if (produced > 0) {
                buf.size += produced
                if (buf.size > MAX_MESSAGE) throw IOException("message too large")
            }
            when (result.status) {
                Status.OK -> Unit
                Status.BUFFER_UNDERFLOW -> return
                Status.BUFFER_OVERFLOW -> {
                    val refreshed = engine.session.applicationBufferSize
                    if (refreshed > cachedAppBufSize) cachedAppBufSize = refreshed
                    val currentRemaining = buf.data.size - (PLAINTEXT_HEADROOM + buf.size)
                    if (buf.data.size > PLAINTEXT_HEADROOM + MAX_MESSAGE + cachedAppBufSize * 2) {
                        throw IOException("message too large")
                    }
                    buf.ensureWritable(currentRemaining + cachedAppBufSize)
                }
                Status.CLOSED -> throw IOException("TLS closed by the phone")
            }
        }
    }

    private fun writeTxLocked(src: ByteArray, offset: Int, length: Int) {
        if (length >= txBuf.size) {
            flushTxLocked()
            rawOutput.write(src, offset, length)
            return
        }
        if (txPos + length > txBuf.size) {
            flushTxLocked()
        }
        System.arraycopy(src, offset, txBuf, txPos, length)
        txPos += length
    }

    private fun flushTxLocked() {
        if (txPos > 0) {
            rawOutput.write(txBuf, 0, txPos)
            txPos = 0
        }
    }

    private fun sendPlainLocked(id: Int, body: ByteArray, offset: Int, length: Int) {
        val frameBodyLen = 2 + length
        if (frameBodyLen > 0xFFFF) throw IOException("frame too large")
        plainHeaderBuf[0] = CONTROL_CHANNEL.toByte()
        plainHeaderBuf[1] = (FLAG_FIRST or FLAG_LAST).toByte()
        plainHeaderBuf[2] = (frameBodyLen ushr 8).toByte()
        plainHeaderBuf[3] = frameBodyLen.toByte()
        plainHeaderBuf[4] = (id ushr 8).toByte()
        plainHeaderBuf[5] = id.toByte()
        writeTxLocked(plainHeaderBuf, 0, 6)
        if (length > 0) writeTxLocked(body, offset, length)
    }

    private fun sendEncryptedLocked(
        channel: Int,
        id: Int,
        body: ByteArray,
        offset: Int,
        length: Int,
        control: Boolean,
    ) {
        val totalLen = 2 + length
        var at = 0
        var bodyPos = offset
        do {
            val end = minOf(at + MAX_FRAGMENT, totalLen)
            val chunkLen = end - at
            var flags = FLAG_ENCRYPTED
            if (at == 0) flags = flags or FLAG_FIRST
            if (end == totalLen) flags = flags or FLAG_LAST
            if (control) flags = flags or FLAG_CONTROL
            val hasTotal = at == 0 && end < totalLen

            if (at == 0) {
                sendStagingBuf[0] = (id ushr 8).toByte()
                sendStagingBuf[1] = id.toByte()
                val copyLen = chunkLen - 2
                if (copyLen > 0) {
                    System.arraycopy(body, bodyPos, sendStagingBuf, 2, copyLen)
                    bodyPos += copyLen
                }
            } else {
                System.arraycopy(body, bodyPos, sendStagingBuf, 0, chunkLen)
                bodyPos += chunkLen
            }

            sendStagingView.limit(chunkLen)
            sendStagingView.position(0)
            wrapDirectIntoTxLocked(channel, flags, hasTotal, totalLen)
            at = end
        } while (at < totalLen)
    }

    private fun ensureTxCapacityLocked(needed: Int) {
        if (txBuf.size - txPos >= needed) return
        if (txPos > 0) flushTxLocked()
        if (txBuf.size < needed) {
            var newCap = txBuf.size
            while (newCap < needed) newCap = maxOf(newCap * 2, needed)
            txBuf = ByteArray(newCap)
            txView = ByteBuffer.wrap(txBuf)
        }
    }

    private fun growTxBufLocked(minCap: Int) {
        val pos = txView.position()
        var newCap = txBuf.size
        while (newCap < minCap) newCap = maxOf(newCap * 2, minCap)
        txBuf = txBuf.copyOf(newCap)
        txView = ByteBuffer.wrap(txBuf)
        txView.position(pos)
    }

    private fun wrapDirectIntoTxLocked(
        channel: Int,
        flags: Int,
        hasTotal: Boolean,
        totalLen: Int,
    ) {
        val headerSize = if (hasTotal) 8 else 4
        ensureTxCapacityLocked(headerSize + cachedPacketBufSize)
        val headerStart = txPos
        val cipherStart = headerStart + headerSize
        txView.limit(txBuf.size)
        txView.position(cipherStart)
        do {
            if (txView.remaining() < cachedPacketBufSize) {
                growTxBufLocked(txView.position() + cachedPacketBufSize)
            }
            val result = engine.wrap(sendStagingView, txView)
            if (result.status == Status.BUFFER_OVERFLOW) {
                val refreshed = engine.session.packetBufferSize
                if (refreshed > cachedPacketBufSize) cachedPacketBufSize = refreshed
                growTxBufLocked(txView.position() + cachedPacketBufSize * 2)
                continue
            }
            if (result.status != Status.OK) throw IOException("TLS wrap: ${result.status}")
        } while (sendStagingView.hasRemaining())

        val cipherEnd = txView.position()
        val cipherLen = cipherEnd - cipherStart
        if (cipherLen > 0xFFFF) throw IOException("frame too large")
        txBuf[headerStart] = channel.toByte()
        txBuf[headerStart + 1] = flags.toByte()
        txBuf[headerStart + 2] = (cipherLen ushr 8).toByte()
        txBuf[headerStart + 3] = cipherLen.toByte()
        if (hasTotal) {
            txBuf[headerStart + 4] = (totalLen ushr 24).toByte()
            txBuf[headerStart + 5] = (totalLen ushr 16).toByte()
            txBuf[headerStart + 6] = (totalLen ushr 8).toByte()
            txBuf[headerStart + 7] = totalLen.toByte()
        }
        txPos = cipherEnd
    }

    companion object {
        const val CONTROL_CHANNEL = 0
        /** Leading writable headroom reserved in every channel buffer (>= WireFormat.VIDEO_HEADER_SIZE). */
        internal const val PLAINTEXT_HEADROOM = WireFormat.VIDEO_HEADER_SIZE
        private const val PREALLOC_CAP = 256 * 1024
        private const val FLAG_FIRST = 0x01
        private const val FLAG_LAST = 0x02
        private const val FLAG_CONTROL = 0x04
        private const val FLAG_ENCRYPTED = 0x08
        private const val MAX_FRAGMENT = 0x4000
        private const val MAX_MESSAGE = 8 * 1024 * 1024
        private val EMPTY_BUFFER: ByteBuffer = ByteBuffer.allocate(0)

        fun u16(value: Int): ByteArray = byteArrayOf((value ushr 8).toByte(), value.toByte())
    }
}
