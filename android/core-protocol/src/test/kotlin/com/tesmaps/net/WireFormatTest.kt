package com.tesmaps.net

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WireFormatTest {

    @Test
    fun videoFrameEncodeDecodeMatchesExactByteLayout() {
        val annexB = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())
        val seq = 0x1234
        val tsUs = 0x0102030405060708L
        val width = 1920
        val height = 1080

        val encoded = WireFormat.encodeVideoFrame(
            flags = WireFormat.FLAG_VIDEO_KEYFRAME,
            seq = seq,
            timestampUs = tsUs,
            width = width,
            height = height,
            payload = annexB,
        )

        assertEquals(16 + annexB.size, encoded.size)
        assertEquals(0x01, encoded[0].toInt() and 0xFF)
        assertEquals(0x01, encoded[1].toInt() and 0xFF)
        // seq u16 LE = 0x1234 -> 0x34, 0x12
        assertEquals(0x1234, WireFormat.videoSeq(encoded))
        assertEquals(0x34, encoded[2].toInt() and 0xFF)
        assertEquals(0x12, encoded[3].toInt() and 0xFF)
        // timestampUs u64 LE
        assertEquals(0x08, encoded[4].toInt() and 0xFF)
        assertEquals(0x07, encoded[5].toInt() and 0xFF)
        assertEquals(0x01, encoded[11].toInt() and 0xFF)
        // width 1920 = 0x0780 -> 0x80, 0x07
        assertEquals(0x80, encoded[12].toInt() and 0xFF)
        assertEquals(0x07, encoded[13].toInt() and 0xFF)
        // height 1080 = 0x0438 -> 0x38, 0x04
        assertEquals(0x38, encoded[14].toInt() and 0xFF)
        assertEquals(0x04, encoded[15].toInt() and 0xFF)

        val decoded = WireFormat.decodeVideoFrame(encoded)
        assertTrue(decoded.isKeyframe)
        assertFalse(decoded.isSpsPpsOnly)
        assertEquals(seq, decoded.seq)
        assertEquals(tsUs, decoded.timestampUs)
        assertEquals(width, decoded.width)
        assertEquals(height, decoded.height)
        assertArrayEquals(annexB, decoded.payload)
    }

    @Test
    fun audioFrameEncodeDecodeMatchesExactByteLayout() {
        val samples = shortArrayOf(0, 1000, -1000, Short.MAX_VALUE, Short.MIN_VALUE)
        val tsUs = 9_876_543_210L
        val encoded = WireFormat.encodeAudioFrameFromShorts(
            streamId = WireFormat.AUDIO_STREAM_MEDIA,
            flags = WireFormat.FLAG_AUDIO_STEREO or WireFormat.FLAG_AUDIO_DUCK,
            sampleRate = 48_000,
            timestampUs = tsUs,
            samples = samples,
        )

        assertEquals(16 + samples.size * 2, encoded.size)
        assertEquals(0x02, encoded[0].toInt() and 0xFF)
        assertEquals(1, encoded[1].toInt() and 0xFF)
        assertEquals(0, encoded[2].toInt() and 0xFF)
        assertEquals(0x05, encoded[3].toInt() and 0xFF)
        // 48000 = 0x0000BB80 -> 0x80, 0xBB, 0x00, 0x00
        assertEquals(0x80, encoded[4].toInt() and 0xFF)
        assertEquals(0xBB, encoded[5].toInt() and 0xFF)
        assertEquals(0x00, encoded[6].toInt() and 0xFF)
        assertEquals(0x00, encoded[7].toInt() and 0xFF)

        val decoded = WireFormat.decodeAudioFrame(encoded)
        assertEquals(WireFormat.AUDIO_STREAM_MEDIA, decoded.streamId)
        assertEquals(WireFormat.AUDIO_CODEC_PCM_S16LE, decoded.codec)
        assertTrue(decoded.isStereo)
        assertTrue(decoded.isDuck)
        assertFalse(decoded.isEnd)
        assertEquals(48_000, decoded.sampleRate)
        assertEquals(tsUs, decoded.timestampUs)
        // Verify sample[1] = 1000 = 0x03E8 -> 0xE8, 0x03
        assertEquals(0xE8, decoded.pcmPayload[2].toInt() and 0xFF)
        assertEquals(0x03, decoded.pcmPayload[3].toInt() and 0xFF)
    }

    @Test
    fun multiTouchBinaryEncodeDecodeMatchesExactByteLayout() {
        val event = WireFormat.TouchEvent(
            action = WireFormat.TOUCH_ACTION_POINTER_DOWN,
            actionIndex = 1,
            pointers = listOf(
                WireFormat.TouchPointer(pointerId = 0, xNorm = 32768, yNorm = 16384, reserved = 0),
                WireFormat.TouchPointer(pointerId = 7, xNorm = 65535, yNorm = 0, reserved = 42),
            ),
        )
        val encoded = WireFormat.encodeTouchEvent(event)
        assertEquals(4 + 2 * 8, encoded.size)
        assertEquals(0x10, encoded[0].toInt() and 0xFF)
        assertEquals(3, encoded[1].toInt() and 0xFF)
        assertEquals(1, encoded[2].toInt() and 0xFF)
        assertEquals(2, encoded[3].toInt() and 0xFF)

        val decoded = WireFormat.decodeTouchEvent(encoded)
        assertEquals(event, decoded)
        assertEquals("PD", decoded.actionLabel)
        assertEquals(0.5f, decoded.pointers[0].xFloat, 0.001f)
        assertEquals(1.0f, decoded.pointers[1].xFloat, 0.0001f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun touchRejectsZeroPointers() {
        val bad = byteArrayOf(0x10, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        WireFormat.decodeTouchEvent(bad)
    }

    @Test(expected = IllegalArgumentException::class)
    fun touchRejectsMoreThanFivePointers() {
        val bad = ByteArray(4 + 6 * 8)
        bad[0] = 0x10
        bad[1] = 0
        bad[2] = 0
        bad[3] = 6
        WireFormat.decodeTouchEvent(bad)
    }

    @Test
    fun readsTheShapeOfThePage() {
        fun viewport(json: String) =
            (WireFormat.decodeControlMessage("{\"type\":\"config\"$json}".toByteArray()) as WireFormat.ControlMessage.Config).viewport
        assertEquals(WireFormat.Viewport(1100, 1000), viewport(",\"viewport\":{\"width\":1100,\"height\":1000}"))
        assertEquals(
            WireFormat.Viewport(968, 756, 1.22),
            viewport(",\"viewport\":{\"width\":968,\"height\":756,\"dpr\":1.22}"),
        )
        assertEquals(1181, WireFormat.Viewport(968, 756, 1.22).physicalWidth)
        assertEquals(922, WireFormat.Viewport(968, 756, 1.22).physicalHeight)
        assertEquals(null, viewport(""))
        assertEquals(null, viewport(",\"viewport\":{\"width\":0,\"height\":1000}"))
        assertTrue(WireFormat.Viewport(1100, 1000).isClose(WireFormat.Viewport(1110, 1000)))
        assertTrue(WireFormat.Viewport(968, 756, 1.22).isClose(WireFormat.Viewport(970, 758, 1.22)))
        assertTrue(!WireFormat.Viewport(968, 756).isClose(WireFormat.Viewport(968, 756, 1.22)))
        assertTrue(!WireFormat.Viewport(968, 756, 1.22).isClose(WireFormat.Viewport(968, 756, 2.0)))
        assertTrue(!WireFormat.Viewport(1100, 1000).isClose(WireFormat.Viewport.WIDE))
    }

    @Test
    fun controlMessagesRoundTripJson() {
        val webPing = WireFormat.decodeControlMessage(
            """{"type":"ping","seq":42,"clientTsMs":123456789}""".toByteArray()
        ) as WireFormat.ControlMessage.Ping
        assertEquals(123456789L, webPing.ts)
        assertEquals(42L, webPing.seq)

        val pongJson = WireFormat.encodeControlMessage(
            WireFormat.ControlMessage.Pong(ts = webPing.ts, serverTs = 123456800L, seq = webPing.seq, videoSeq = 65535)
        ).toString(Charsets.UTF_8)
        assertTrue(pongJson.contains("\"clientTsMs\":123456789"))
        assertTrue(pongJson.contains("\"serverTsMs\":123456800"))
        val decodedPong = WireFormat.decodeControlMessage(pongJson.toByteArray())
        assertEquals(
            WireFormat.ControlMessage.Pong(ts = 123456789L, serverTs = 123456800L, seq = 42L, videoSeq = 65535),
            decodedPong,
        )

        val idr = WireFormat.ControlMessage.IdrRequest(reason = "queue_drop")
        val decodedIdr = WireFormat.decodeControlMessage(WireFormat.encodeControlMessage(idr))
        assertEquals(idr, decodedIdr)

        val smokeCmd = WireFormat.decodeControlMessage(
            """{"type":"smoke_cmd","cmd":"set_video","width":1280,"height":720,"fps":60}""".toByteArray()
        ) as WireFormat.ControlMessage.SmokeCmd
        assertEquals("set_video", smokeCmd.cmd)
        assertEquals(1280, smokeCmd.width)
        assertEquals(720, smokeCmd.height)
        assertEquals(60, smokeCmd.fps)

        val telemetry = WireFormat.decodeControlMessage(
            """{"type":"telemetry","rttMs":4.5,"decodedFps":59.9,"droppedFrames":0}""".toByteArray()
        ) as WireFormat.ControlMessage.Telemetry
        assertEquals(4.5, telemetry.rttMs!!, 0.001)

        val smokeEvent = WireFormat.ControlMessage.SmokeEvent(
            event = "hfp_test",
            status = "ok",
            detail = "played",
            metrics = buildJsonObject { put("scoSetupMs", 312) },
            tsMs = 999L,
            scoSetupMs = 312L,
        )
        val encodedEvent = WireFormat.encodeControlMessage(smokeEvent)
        assertTrue(encodedEvent.toString(Charsets.UTF_8).contains("\"scoSetupMs\":312"))
        val decodedEvent = WireFormat.decodeControlMessage(encodedEvent) as WireFormat.ControlMessage.SmokeEvent
        assertEquals("hfp_test", decodedEvent.event)
        assertEquals("ok", decodedEvent.status)
        assertEquals(999L, decodedEvent.tsMs)
        assertEquals(312L, decodedEvent.scoSetupMs)
    }

    @Test
    fun streamEnvelopesPrependExpectedFraming() {
        val payload = byteArrayOf(1, 2, 3)
        val bidi = WireFormat.encodeBidiEnvelope(WireFormat.TYPE_CONTROL, payload)
        assertEquals(8, bidi.size)
        assertEquals(0x01, bidi[0].toInt() and 0xFF)
        assertEquals(3, bidi[1].toInt() and 0xFF)
        assertEquals(0, bidi[2].toInt() and 0xFF)

        val uni = WireFormat.encodeVideoUniEnvelope(payload)
        assertEquals(7, uni.size)
        assertEquals(3, uni[0].toInt() and 0xFF)
        assertEquals(1, uni[4].toInt() and 0xFF)
    }

    @Test
    fun writeVideoHeaderInPlaceMatchesEncodeVideoFrame() {
        val payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x88.toByte(), 0x84.toByte())
        val headroom = 10
        val buf = ByteArray(headroom + WireFormat.VIDEO_HEADER_SIZE + payload.size + 4) { 0x5A }
        System.arraycopy(payload, 0, buf, headroom + WireFormat.VIDEO_HEADER_SIZE, payload.size)

        val ts = 0x71020304050607F8L
        WireFormat.writeVideoHeader(
            out = buf,
            offset = headroom,
            flags = WireFormat.FLAG_VIDEO_KEYFRAME,
            seq = 0xBEEF,
            timestampUs = ts,
            width = 1920,
            height = 1080,
        )

        val expected = WireFormat.encodeVideoFrame(
            flags = WireFormat.FLAG_VIDEO_KEYFRAME,
            seq = 0xBEEF,
            timestampUs = ts,
            width = 1920,
            height = 1080,
            payload = payload,
        )
        assertEquals(0xBEEF, WireFormat.videoSeq(buf, headroom))
        assertArrayEquals(expected, buf.copyOfRange(headroom, headroom + expected.size))
        // Guard bytes before and after must remain untouched.
        for (i in 0 until headroom) assertEquals(0x5A.toByte(), buf[i])
        for (i in headroom + expected.size until buf.size) assertEquals(0x5A.toByte(), buf[i])
    }

    @Test
    fun u64LeRoundTripsBoundaryValues() {
        val buf = ByteArray(16)
        val cases = longArrayOf(0L, 1L, -1L, Long.MIN_VALUE, Long.MAX_VALUE, 0x0102030405060708L, 0xFEDCBA9876543210UL.toLong())
        for (v in cases) {
            WireFormat.writeU64Le(buf, 4, v)
            assertEquals(v, WireFormat.readU64Le(buf, 4))
        }
    }
}
