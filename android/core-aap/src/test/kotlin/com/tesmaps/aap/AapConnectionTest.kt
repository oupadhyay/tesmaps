package com.tesmaps.aap

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.EOFException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.nio.ByteBuffer
import java.util.Random
import java.util.concurrent.CompletableFuture
import javax.net.ssl.SSLEngine

/** Framing that the session tests do not reach: how the phone may cut its messages. */
class AapConnectionTest {
    private val toCar = PipedOutputStream()
    private val toPhone = PipedOutputStream()
    private val phoneTls: SSLEngine = certificates.phoneTls.createSSLEngine().apply { useClientMode = false }
    private val car = AapConnection(certificates.identity.engine(), PipedInputStream(toCar, 4 shl 20), toPhone)
    private val phone = AapConnection(phoneTls, PipedInputStream(toPhone, 1 shl 20), toCar)
    private val random = Random(1)

    @Before
    fun handshake() {
        val phoneSide = CompletableFuture.runAsync(phone::handshake)
        car.handshake()
        phoneSide.get()
    }

    private fun bytes(size: Int) = ByteArray(size).also(random::nextBytes)

    private fun record(plain: ByteArray): ByteArray {
        val out = ByteBuffer.allocate(32 * 1024) // The engine wants room for the largest record.
        check(phoneTls.wrap(ByteBuffer.wrap(plain), out).bytesConsumed() == plain.size)
        return out.array().copyOf(out.position())
    }

    /** One AAP frame. [total] makes it the first of several. */
    private fun frame(channel: Int, flags: Int, body: ByteArray, total: Int? = null) {
        val out = ByteBuffer.allocate(8 + body.size).put(channel.toByte()).put(flags.toByte()).putShort(body.size.toShort())
        if (total != null) out.putInt(total)
        out.put(body)
        toCar.write(out.array(), 0, out.position())
    }

    private fun assertReceives(channel: Int, message: ByteArray) {
        val received = car.receive()
        assertEquals(channel, received.channel)
        assertArrayEquals(message, received.data.copyOfRange(AapMessage.HEADROOM, received.data.size))
    }

    @Test
    fun carriesEverySizeBothWays() {
        for (size in listOf(0, 1, 100, 16_381, 16_382, 16_383, 32_766, 32_767, 200_000, 1_000_000)) {
            val body = bytes(size)
            phone.send(2, 0, body)
            assertReceives(2, byteArrayOf(0, 0) + body)
            val answer = CompletableFuture.supplyAsync(phone::receive)
            car.send(3, 0x8001, body)
            assertEquals(3 to 0x8001, answer.get().let { it.channel to it.id })
            assertArrayEquals(body, answer.get().body)
        }
    }

    @Test
    fun acceptsRecordsThatDoNotMatchTheFrames() {
        // Two records in one frame.
        val message = bytes(3_000)
        frame(2, 0x0B, record(message.copyOf(1_000)) + record(message.copyOfRange(1_000, 3_000)))
        assertReceives(2, message)
        // One record over two frames, then a record that starts in one frame and ends in the next.
        val one = record(message.copyOf(2_000))
        val two = record(message.copyOfRange(2_000, 3_000))
        frame(2, 0x09, one.copyOf(700), total = 3_000)
        frame(2, 0x08, one.copyOfRange(700, one.size) + two.copyOf(20))
        frame(2, 0x0A, two.copyOfRange(20, two.size))
        assertReceives(2, message)
        // And the usual case still works after that.
        frame(2, 0x0B, record(message))
        assertReceives(2, message)
    }

    @Test
    fun keepsMessagesOfTwoChannelsApart() {
        val video = bytes(20_000)
        val audio = bytes(500)
        frame(2, 0x09, record(video.copyOf(16_384)), total = video.size)
        frame(5, 0x0B, record(audio))
        frame(2, 0x0A, record(video.copyOfRange(16_384, video.size)))
        assertReceives(5, audio)
        assertReceives(2, video)
    }

    @Test
    fun survivesAWrongTotalSize() {
        val message = bytes(20_000)
        for (total in listOf(0, 100, 16_384, 19_999, 20_001, 60_000)) {
            frame(2, 0x09, record(message.copyOf(16_384)), total)
            frame(2, 0x0A, record(message.copyOfRange(16_384, message.size)))
            assertReceives(2, message)
        }
    }

    @Test
    fun refusesWhatIsNoMessage() {
        frame(2, 0x08, record(bytes(10)))
        assertThrows("a middle without a start", java.io.IOException::class.java) { car.receive() }
        frame(2, 0x09, record(bytes(10)), total = 9 shl 20)
        assertThrows("too large", java.io.IOException::class.java) { car.receive() }
    }

    @Test
    fun saysWhenThePhoneIsGone() {
        toCar.close()
        assertThrows(EOFException::class.java) { car.receive() }
    }

    companion object {
        @ClassRule @JvmField
        val folder = TemporaryFolder()
        private lateinit var certificates: TestCertificates

        @BeforeClass @JvmStatic
        fun makeCertificates() {
            certificates = TestCertificates(folder.root)
        }
    }
}
