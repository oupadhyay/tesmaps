package com.tesmaps.aap

import com.tesmaps.net.WireFormat
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.ClassRule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** Runs the real client against a fake Android Auto that speaks the same framing and TLS. */
class AapSessionTest {

    private val events = LinkedBlockingQueue<String>()
    private val frames = LinkedBlockingQueue<Triple<ByteArray, Long, Boolean>>()
    private val listener = object : AapSession.Listener {
        override fun onStatus(message: String) { events.add(message) }
        override fun onVideo(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) {
            frames.add(Triple(annexB, timestampUs, isKeyframe))
        }
        override fun onEnded(reason: String, byUser: Boolean) { events.add("ended: $reason${if (byUser) " (user)" else ""}") }
    }
    private val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private val microphone = FakeMicrophone()
    private var config = AapVideoConfig(AapResolution.P720)
    private val session by lazy { AapSession(identity, config, listener, port = server.localPort, microphone = microphone) }
    private var phone: Socket? = null

    private class FakeMicrophone : AapMicrophone {
        var works = true
        var firstAudio = ByteArray(0)
        /** A real recorder needs time to open and close. */
        @Volatile var slowMs = 0L
        val calls = LinkedBlockingQueue<String>()
        val stopReasons = LinkedBlockingQueue<String>()
        @Volatile var onPcm: ((ByteArray) -> Unit)? = null

        override fun start(onPcm: (ByteArray) -> Unit): Boolean {
            calls.add("start")
            Thread.sleep(slowMs)
            if (!works) return false
            this.onPcm = onPcm
            // Audio can arrive before start() returns.
            if (firstAudio.isNotEmpty()) Thread { onPcm(firstAudio) }.apply { start(); join(200) }
            return true
        }

        override fun stop(reason: String) {
            calls.add("stop")
            stopReasons.add(reason)
            Thread.sleep(slowMs)
        }
    }

    @After
    fun close() {
        phone?.close()
        server.close()
    }

    private fun waitFor(prefix: String): String {
        while (true) {
            val event = events.poll(10, SECONDS) ?: throw AssertionError("no event '$prefix'")
            if (event.startsWith(prefix)) return event
        }
    }

    /** Accepts the client and completes everything up to the secure link. */
    private fun connect(): AapConnection {
        session.start()
        server.soTimeout = 10_000
        val socket = server.accept().also { phone = it }
        socket.soTimeout = 10_000
        val engine = phoneTls.createSSLEngine().apply {
            useClientMode = false
            needClientAuth = true
        }
        val link = AapConnection(engine, socket.getInputStream(), socket.getOutputStream())
        val request = link.receive()
        assertEquals(AapId.VERSION_REQUEST, request.id)
        assertArrayEquals(byteArrayOf(0, 1, 0, 6), request.body)
        link.sendPlain(AapId.VERSION_RESPONSE, byteArrayOf(0, 1, 0, 7, 0, 0))
        link.handshake()
        assertEquals(1, engine.session.peerCertificates.size)
        assertEquals(AapId.AUTH_COMPLETE, link.receive().id)
        return link
    }

    private fun AapConnection.expect(channel: Int, id: Int): ProtoMessage {
        val message = receive()
        assertEquals("channel/id", channel to id, message.channel to message.id)
        return ProtoMessage.parse(message.body)
    }

    private fun AapConnection.startVideo() {
        send(AapChannel.VIDEO, AapId.CHANNEL_OPEN_REQUEST, proto { int(1, 0).int(2, AapChannel.VIDEO) }, control = true)
        assertEquals(0, expect(AapChannel.VIDEO, AapId.CHANNEL_OPEN_RESPONSE).int(1))
        send(AapChannel.VIDEO, AapId.MEDIA_SETUP, proto { int(1, 3) })
        assertEquals(2, expect(AapChannel.VIDEO, AapId.MEDIA_CONFIG).int(1))
        assertEquals(1, expect(AapChannel.VIDEO, AapId.VIDEO_FOCUS_NOTIFICATION).int(1))
        send(AapChannel.VIDEO, AapId.MEDIA_START, proto { int(1, 42).int(2, 0) })
        send(AapChannel.VIDEO, AapId.MEDIA_CODEC_CONFIG, CODEC_CONFIG)
        assertEquals(42, expect(AapChannel.VIDEO, AapId.MEDIA_ACK).int(1))
    }

    private fun nal(type: Int, size: Int = 8) = byteArrayOf(0, 0, 0, 1, type.toByte()) + ByteArray(size) { 0x55 }
    private fun data(timestamp: Int, nal: ByteArray) = ByteArray(7) + timestamp.toByte() + nal

    @Test
    fun asksForMarginsAndCountsTouchesFromTheCornerOfThePicture() {
        config = AapVideoConfig.fit(1080, 60, 1000, 1000)
        val link = connect()
        link.send(0, AapId.SERVICE_DISCOVERY_REQUEST, proto { string(4, "phone") })
        val services = link.expect(0, AapId.SERVICE_DISCOVERY_RESPONSE).messages(1)
        val video = services.first { it.int(1) == AapChannel.VIDEO }.message(3)!!.message(4)!!
        assertEquals(listOf(3, 840, 0), listOf(video.int(1), video.int(3), video.int(4)))
        val touch = services.first { it.int(1) == AapChannel.INPUT }.message(4)!!.message(2)!!
        assertEquals(1920 to 1080, touch.int(1) to touch.int(2))

        session.sendTouch(WireFormat.TouchEvent(WireFormat.TOUCH_ACTION_DOWN, 0, listOf(WireFormat.TouchPointer(0, 65535, 65535))))
        val point = link.expect(AapChannel.INPUT, AapId.INPUT_REPORT).message(3)!!.messages(1).single()
        assertEquals(1079 to 1079, point.int(1) to point.int(2))
    }

    @Test
    fun streamsVideoAndTouchThenSaysGoodbye() {
        val link = connect()
        link.send(0, AapId.SERVICE_DISCOVERY_REQUEST, proto { string(4, "phone") })
        val services = link.expect(0, AapId.SERVICE_DISCOVERY_RESPONSE).messages(1)
        assertEquals(setOf(1, 2, 3, 5, 7), services.map { it.int(1) }.toSet())
        val touch = services.first { it.int(1) == AapChannel.INPUT }.message(4)!!.message(2)!!
        assertEquals(1280 to 720, touch.int(1) to touch.int(2))

        link.startVideo()
        // Larger than one fragment, so this covers reassembly too.
        val idr = nal(0x65, 50_000)
        link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, data(7, idr))
        assertEquals(1, link.expect(AapChannel.VIDEO, AapId.MEDIA_ACK).int(2))
        val key = frames.poll(5, SECONDS)!!
        assertArrayEquals(CODEC_CONFIG + idr, key.first)
        assertEquals(7L to true, key.second to key.third)
        link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, data(8, nal(0x41)))
        link.expect(AapChannel.VIDEO, AapId.MEDIA_ACK)
        val delta = frames.poll(5, SECONDS)!!
        assertArrayEquals(nal(0x41), delta.first)
        assertEquals(false, delta.third)

        link.send(0, AapId.PING_REQUEST, proto { int(1, 99) })
        assertEquals(99L, link.expect(0, AapId.PING_RESPONSE).long(1))

        session.sendTouch(WireFormat.TouchEvent(WireFormat.TOUCH_ACTION_POINTER_DOWN, 1, listOf(
            WireFormat.TouchPointer(0, 0, 65535), WireFormat.TouchPointer(3, 32768, 0),
        )))
        val event = link.expect(AapChannel.INPUT, AapId.INPUT_REPORT).message(3)!!
        assertEquals(5 to 1, event.int(3) to event.int(2))
        assertEquals(listOf(Triple(0, 719, 0), Triple(639, 0, 3)), event.messages(1).map { Triple(it.int(1), it.int(2), it.int(3)) })

        session.stop()
        assertEquals(1, link.expect(0, AapId.BYEBYE_REQUEST).int(1))
        link.send(0, AapId.BYEBYE_RESPONSE, ByteArray(0))
        assertEquals("ended: stopped", waitFor("ended"))
    }

    @Test
    fun followsTheDayAndNightSwitch() {
        val link = connect()
        fun askForNight() {
            link.send(AapChannel.SENSOR, AapId.SENSOR_REQUEST, proto { int(1, SENSOR_NIGHT_MODE) })
            link.expect(AapChannel.SENSOR, AapId.SENSOR_RESPONSE)
        }
        fun report() = link.expect(AapChannel.SENSOR, AapId.SENSOR_BATCH).message(10)!!.int(1)
        session.setNightMode(false) // Android Auto has not asked yet, so nothing is sent.
        askForNight()
        assertEquals(0, report())
        session.setNightMode(true)
        assertEquals(1, report())
        session.setNightMode(true) // No change, no message: the next answer belongs to the next request.
        askForNight()
        assertEquals(1, report())
    }

    @Test
    fun keyframeRequestCyclesVideoFocusOnceAndKeepsTheSession() {
        val link = connect()
        link.startVideo()
        link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, data(1, nal(0x65)))
        link.expect(AapChannel.VIDEO, AapId.MEDIA_ACK)
        assertNotNull(frames.poll(5, SECONDS))

        repeat(3) { session.requestKeyframe() }
        assertEquals(2, link.expect(AapChannel.VIDEO, AapId.VIDEO_FOCUS_NOTIFICATION).int(1))
        // The phone may answer the release with its own request, which must not count as the user leaving.
        link.send(AapChannel.VIDEO, AapId.VIDEO_FOCUS_REQUEST, proto { int(2, 2).int(3, 0) })
        assertEquals(1, link.expect(AapChannel.VIDEO, AapId.VIDEO_FOCUS_NOTIFICATION).int(1))
        assertEquals(1, link.expect(AapChannel.VIDEO, AapId.VIDEO_FOCUS_NOTIFICATION).int(1))
        link.send(0, AapId.PING_REQUEST, proto { int(1, 5) })
        link.expect(0, AapId.PING_RESPONSE)
        assertNull("no other cycle was queued", frames.poll())

        // Once the keyframe has arrived, a page that joins next must not wait for the long timeout.
        link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, data(2, nal(0x65)))
        link.expect(AapChannel.VIDEO, AapId.MEDIA_ACK)
        Thread.sleep(700)
        session.requestKeyframe()
        assertEquals(2, link.expect(AapChannel.VIDEO, AapId.VIDEO_FOCUS_NOTIFICATION).int(1))
        assertEquals(1, link.expect(AapChannel.VIDEO, AapId.VIDEO_FOCUS_NOTIFICATION).int(1))
    }

    private fun AapConnection.askForMicrophone(open: Boolean) =
        send(AapChannel.MICROPHONE, AapId.MICROPHONE_REQUEST, proto { bool(1, open).int(4, 2) })

    /** Returns the timestamp and the PCM of the next microphone message. */
    private fun AapConnection.expectSpeech(): Pair<Long, ByteArray> {
        val message = receive()
        assertEquals(AapChannel.MICROPHONE to AapId.MEDIA_DATA, message.channel to message.id)
        return java.nio.ByteBuffer.wrap(message.body).long to message.body.copyOfRange(8, message.body.size)
    }

    private fun speech(size: Int, seed: Int) = ByteArray(size) { (it * 31 + seed).toByte() }

    @Test
    fun sendsSpeechWhileTheMicrophoneIsOpen() {
        val link = connect()
        link.send(AapChannel.MICROPHONE, AapId.CHANNEL_OPEN_REQUEST, proto { int(1, 0).int(2, AapChannel.MICROPHONE) }, control = true)
        link.expect(AapChannel.MICROPHONE, AapId.CHANNEL_OPEN_RESPONSE)
        link.send(AapChannel.MICROPHONE, AapId.MEDIA_SETUP, proto { int(1, 1) })
        assertEquals(2, link.expect(AapChannel.MICROPHONE, AapId.MEDIA_CONFIG).int(1))

        val first = speech(5000, 1)
        microphone.firstAudio = first
        link.askForMicrophone(true)
        val answer = link.expect(AapChannel.MICROPHONE, AapId.MICROPHONE_RESPONSE)
        assertEquals("the answer comes before the audio", 0 to 1, answer.int(1) to answer.int(2))

        val rest = speech(3192, 2)
        for ((from, to) in listOf(0 to 640, 640 to 1280, 1280 to 3192)) microphone.onPcm!!(rest.copyOfRange(from, to))
        val (firstTime, one) = link.expectSpeech()
        val (secondTime, two) = link.expectSpeech()
        assertEquals(4096 to 4096, one.size to two.size)
        assertArrayEquals(first + rest, one + two)
        assertTrue("$firstTime < $secondTime", firstTime < secondTime)
        // Acknowledgements are allowed and need no answer.
        link.send(AapChannel.MICROPHONE, AapId.MEDIA_ACK, proto { int(1, 1).int(2, 1) })

        link.askForMicrophone(false)
        assertEquals(0, link.expect(AapChannel.MICROPHONE, AapId.MICROPHONE_RESPONSE).int(1))
        assertEquals(listOf("start", "stop"), microphone.calls.toList())
        microphone.onPcm!!(speech(9000, 3))
        link.send(0, AapId.PING_REQUEST, proto { int(1, 5) })
        link.expect(0, AapId.PING_RESPONSE) // and no late audio before it

        microphone.firstAudio = ByteArray(0)
        link.askForMicrophone(true)
        assertEquals(2, link.expect(AapChannel.MICROPHONE, AapId.MICROPHONE_RESPONSE).int(2))
        microphone.onPcm!!(speech(4096, 4))
        assertArrayEquals("nothing is left from the last time", speech(4096, 4), link.expectSpeech().second)
    }

    @Test
    fun aSlowMicrophoneDoesNotHoldUpTheVideo() {
        val link = connect()
        link.startVideo()
        link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, data(1, nal(0x65)))
        link.expect(AapChannel.VIDEO, AapId.MEDIA_ACK)
        assertNotNull(frames.poll(5, SECONDS))

        microphone.slowMs = 700
        val slowest = listOf(true, false).maxOf { open ->
            link.askForMicrophone(open)
            val sent = System.nanoTime()
            link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, data(2, nal(0x41)))
            assertNotNull(frames.poll(5, SECONDS))
            val heldUpMs = (System.nanoTime() - sent) / 1_000_000
            // The microphone's answer and the video's acknowledgement may come in either order.
            assertEquals(
                setOf(AapId.MEDIA_ACK, AapId.MICROPHONE_RESPONSE),
                setOf(link.receive().id, link.receive().id),
            )
            heldUpMs
        }
        assertTrue("video was held up for $slowest ms", slowest < 300)
        assertEquals(listOf("start", "stop"), microphone.calls.toList())
    }

    @Test
    fun refusesVoiceInputWithoutAWorkingMicrophone() {
        microphone.works = false
        val link = connect()
        link.askForMicrophone(true)
        assertEquals(-7L, link.expect(AapChannel.MICROPHONE, AapId.MICROPHONE_RESPONSE).long(1))
        waitFor("Voice input is not available")
        link.send(0, AapId.PING_REQUEST, proto { int(1, 5) })
        link.expect(0, AapId.PING_RESPONSE)
    }

    @Test
    fun aLostConnectionStopsTheMicrophone() {
        val link = connect()
        link.askForMicrophone(true)
        link.expect(AapChannel.MICROPHONE, AapId.MICROPHONE_RESPONSE)
        phone!!.close()
        waitFor("ended")
        assertEquals(listOf("start", "stop"), microphone.calls.toList())
    }

    @Test
    fun closesAMicrophoneThatAndroidAutoLeftOpen() {
        val link = connect()
        fun open() {
            link.askForMicrophone(true)
            assertEquals(0, nextMicrophoneAnswer(link).int(1))
        }
        fun speak(seconds: Int) = repeat(seconds * 50) { microphone.onPcm!!(ByteArray(640)) }

        open()
        speak(119)
        assertEquals("a long dictation goes on", null, microphone.stopReasons.poll(300, MILLISECONDS))
        speak(2)
        assertEquals("time limit of 120 s", microphone.stopReasons.poll(5, SECONDS))
        speak(130)
        assertEquals("once", null, microphone.stopReasons.poll(300, MILLISECONDS))

        // Android Auto still thinks that it is open. Its next request must work in either case.
        link.askForMicrophone(false)
        assertEquals(0, nextMicrophoneAnswer(link).int(1))
        open()
        speak(5)
        open()
        assertEquals("Android Auto opened it again", microphone.stopReasons.poll(5, SECONDS))
        speak(119) // The limit counts from the last request.
        assertEquals(null, microphone.stopReasons.poll(300, MILLISECONDS))
        link.askForMicrophone(false)
        assertEquals("Android Auto closed it", microphone.stopReasons.poll(5, SECONDS))
    }

    /** Skips the speech that was sent before the answer. */
    private fun nextMicrophoneAnswer(link: AapConnection): ProtoMessage {
        while (true) {
            val message = link.receive()
            if (message.id == AapId.MICROPHONE_RESPONSE) return ProtoMessage.parse(message.body)
            assertEquals(AapId.MEDIA_DATA, message.id)
        }
    }

    @Test
    fun aPhoneThatStopsReadingNeverBlocksTheMicrophone() {
        val link = connect()
        link.askForMicrophone(true)
        link.expect(AapChannel.MICROPHONE, AapId.MICROPHONE_RESPONSE)
        val started = System.nanoTime()
        repeat(20_000) { microphone.onPcm!!(ByteArray(4096)) } // 80 MB, more than any socket buffer
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue("took $seconds s", seconds < 5)
    }

    @Test
    fun exitInAndroidAutoEndsTheSession() {
        val link = connect()
        link.startVideo()
        link.send(AapChannel.VIDEO, AapId.MEDIA_DATA, data(1, nal(0x65)))
        link.expect(AapChannel.VIDEO, AapId.MEDIA_ACK)
        link.send(AapChannel.VIDEO, AapId.VIDEO_FOCUS_REQUEST, proto { int(2, 2).int(3, 2) })
        link.expect(0, AapId.BYEBYE_REQUEST)
        phone!!.close()
        assertEquals("ended: closed from the Android Auto screen (user)", waitFor("ended"))
    }

    @Test
    fun reportsAMissingServer() {
        server.close()
        session.start()
        assertTrue(waitFor("ended").contains("head unit server is not running"))
    }

    @Test
    fun loadsNoIdentityFromAnEmptyFolder() = assertNull(HeadUnitIdentity.load(folder.newFolder()))

    companion object {
        private val CODEC_CONFIG = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 3, 0, 0, 0, 1, 0x68, 4)

        @ClassRule @JvmField
        val folder = TemporaryFolder()
        private lateinit var identity: HeadUnitIdentity
        private lateinit var phoneTls: SSLContext

        /** Makes throwaway certificates with the JDK's keytool. */
        @BeforeClass @JvmStatic
        fun makeCertificates() {
            val store = File(folder.root, "test.p12")
            val password = "throwaway"
            val keytool = File(System.getProperty("java.home"), "bin/keytool").path
            val log = ProcessBuilder(
                keytool, "-genkeypair", "-alias", "t", "-keyalg", "RSA", "-keysize", "2048", "-dname", "CN=test",
                "-storetype", "PKCS12", "-keystore", store.path, "-storepass", password,
            ).redirectErrorStream(true).start()
            val output = log.inputStream.bufferedReader().readText()
            check(log.waitFor() == 0) { output }

            val keys = KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it, password.toCharArray()) } }
            fun pem(label: String, der: ByteArray) =
                "-----BEGIN $label-----\n${Base64.getMimeEncoder().encodeToString(der)}\n-----END $label-----\n"
            File(folder.root, HeadUnitIdentity.CERT_FILE).writeText(pem("CERTIFICATE", keys.getCertificate("t").encoded))
            File(folder.root, HeadUnitIdentity.KEY_FILE)
                .writeText(pem("PRIVATE KEY", keys.getKey("t", password.toCharArray()).encoded))
            identity = HeadUnitIdentity.load(folder.root)!!

            val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password.toCharArray()) }
            val trust = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("t", keys.getCertificate("t")) })
            }
            phoneTls = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, trust.trustManagers, null) }
        }
    }
}
