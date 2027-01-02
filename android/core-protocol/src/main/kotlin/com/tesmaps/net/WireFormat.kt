package com.tesmaps.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Phase 0 locked binary & JSON wire contract shared across Web, Rust (wtransport), and Android.
 */
object WireFormat {

    // Frame / message types
    const val TYPE_CONTROL: Int = 0x01
    const val TYPE_VIDEO: Int = 0x01
    const val TYPE_AUDIO: Int = 0x02
    const val TYPE_TOUCH: Int = 0x10

    // Header sizes
    const val VIDEO_HEADER_SIZE: Int = 16
    const val AUDIO_HEADER_SIZE: Int = 16
    const val TOUCH_HEADER_SIZE: Int = 4
    const val TOUCH_POINTER_SIZE: Int = 8
    const val MAX_TOUCH_POINTERS: Int = 5

    // Video flags (byte 1 of videoFrame)
    const val FLAG_VIDEO_KEYFRAME: Int = 0x01
    const val FLAG_VIDEO_SPS_PPS_ONLY: Int = 0x02

    // Audio stream IDs (byte 1 of audioFrame)
    const val AUDIO_STREAM_MEDIA: Int = 1
    const val AUDIO_STREAM_SPEECH: Int = 2
    const val AUDIO_STREAM_SYSTEM: Int = 3

    // Audio codecs (byte 2 of audioFrame)
    const val AUDIO_CODEC_PCM_S16LE: Int = 0

    // Audio flags (byte 3 of audioFrame)
    const val FLAG_AUDIO_DUCK: Int = 0x01
    const val FLAG_AUDIO_END: Int = 0x02
    const val FLAG_AUDIO_STEREO: Int = 0x04

    // Touch actions (byte 1 of touch payload)
    const val TOUCH_ACTION_DOWN: Int = 0
    const val TOUCH_ACTION_UP: Int = 1
    const val TOUCH_ACTION_MOVE: Int = 2
    const val TOUCH_ACTION_POINTER_DOWN: Int = 3
    const val TOUCH_ACTION_POINTER_UP: Int = 4
    const val TOUCH_ACTION_CANCEL: Int = 5

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    data class VideoFrame(
        val flags: Int,
        val seq: Int,
        val timestampUs: Long,
        val width: Int,
        val height: Int,
        val payload: ByteArray,
    ) {
        val isKeyframe: Boolean get() = (flags and FLAG_VIDEO_KEYFRAME) != 0
        val isSpsPpsOnly: Boolean get() = (flags and FLAG_VIDEO_SPS_PPS_ONLY) != 0

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is VideoFrame) return false
            return flags == other.flags &&
                seq == other.seq &&
                timestampUs == other.timestampUs &&
                width == other.width &&
                height == other.height &&
                payload.contentEquals(other.payload)
        }

        override fun hashCode(): Int {
            var result = flags
            result = 31 * result + seq
            result = 31 * result + timestampUs.hashCode()
            result = 31 * result + width
            result = 31 * result + height
            result = 31 * result + payload.contentHashCode()
            return result
        }
    }

    data class AudioFrame(
        val streamId: Int,
        val codec: Int,
        val flags: Int,
        val sampleRate: Int,
        val timestampUs: Long,
        val pcmPayload: ByteArray,
    ) {
        val isDuck: Boolean get() = (flags and FLAG_AUDIO_DUCK) != 0
        val isEnd: Boolean get() = (flags and FLAG_AUDIO_END) != 0
        val isStereo: Boolean get() = (flags and FLAG_AUDIO_STEREO) != 0

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is AudioFrame) return false
            return streamId == other.streamId &&
                codec == other.codec &&
                flags == other.flags &&
                sampleRate == other.sampleRate &&
                timestampUs == other.timestampUs &&
                pcmPayload.contentEquals(other.pcmPayload)
        }

        override fun hashCode(): Int {
            var result = streamId
            result = 31 * result + codec
            result = 31 * result + flags
            result = 31 * result + sampleRate
            result = 31 * result + timestampUs.hashCode()
            result = 31 * result + pcmPayload.contentHashCode()
            return result
        }
    }

    data class TouchPointer(
        val pointerId: Int,
        val xNorm: Int,
        val yNorm: Int,
        val reserved: Int = 0,
    ) {
        val xFloat: Float get() = xNorm.coerceIn(0, 65535) / 65535f
        val yFloat: Float get() = yNorm.coerceIn(0, 65535) / 65535f
    }

    data class TouchEvent(
        val action: Int,
        val actionIndex: Int,
        val pointers: List<TouchPointer>,
    ) {
        val actionLabel: String
            get() = when (action) {
                TOUCH_ACTION_DOWN -> "DN"
                TOUCH_ACTION_UP -> "UP"
                TOUCH_ACTION_MOVE -> "MV"
                TOUCH_ACTION_POINTER_DOWN -> "PD"
                TOUCH_ACTION_POINTER_UP -> "PU"
                TOUCH_ACTION_CANCEL -> "CN"
                else -> "??"
            }
    }

    data class Viewport(val width: Int, val height: Int, val dpr: Double? = null) {
        /** Display width in physical pixels when [dpr] is known. */
        val physicalWidth: Int?
            get() = dpr?.let { Math.round(width * it).toInt().coerceIn(100, 20_000) }

        /** Display height in physical pixels when [dpr] is known. */
        val physicalHeight: Int?
            get() = dpr?.let { Math.round(height * it).toInt().coerceIn(100, 20_000) }

        /** Restarting Android Auto takes seconds, so a slightly different shape or pixel scale is not worth it. */
        fun isClose(other: Viewport): Boolean {
            val ratio = width.toDouble() * other.height / (height.toDouble() * other.width)
            if (ratio !in 0.98..1.02) return false
            if (dpr == null && other.dpr == null) return true
            if (dpr == null || other.dpr == null) return false
            val scale = (width * dpr) / (other.width * other.dpr)
            return scale in 0.95..1.05
        }

        companion object {
            val WIDE = Viewport(1920, 1080)

            fun of(width: Int?, height: Int?, dpr: Double? = null): Viewport? =
                if (width in 100..20_000 && height in 100..20_000) {
                    Viewport(width!!, height!!, dpr?.takeIf { it.isFinite() && it in 0.5..6.0 })
                } else {
                    null
                }
        }
    }

    sealed class ControlMessage {
        data class Hello(
            val role: String,
            val version: String,
            val extra: JsonObject = JsonObject(emptyMap()),
        ) : ControlMessage()

        data class Config(
            val width: Int?,
            val height: Int?,
            val fps: Int?,
            val audioMode: String? = null,
            val videoPreset: String? = null,
            val virtualIp: String? = null,
            val hfpPaddingMs: Int? = null,
            val transport: String? = null,
            val nightMode: Boolean? = null,
            /** Room for the picture on the page, in any unit: only its shape counts. */
            val viewport: Viewport? = null,
        ) : ControlMessage()

        /** [thermal] is Android's `PowerManager` status, 0 (cool) to 6. The page offers 720p when it rises. */
        data class PhoneStatus(val thermal: Int) : ControlMessage()

        data class IdrRequest(val reason: String? = null) : ControlMessage()

        data class Ping(val ts: Long, val seq: Long? = null) : ControlMessage()

        /** [videoSeq] is the last video frame sent on this link, so that the browser can tell a stall from a still picture. */
        data class Pong(val ts: Long, val serverTs: Long, val seq: Long? = null, val videoSeq: Int? = null) : ControlMessage()

        data class Telemetry(val payload: JsonObject) : ControlMessage() {
            val rttMs: Double?
                get() = payload["rttMs"]?.jsonPrimitive?.doubleOrNull
                    ?: payload["rtt_ms"]?.jsonPrimitive?.doubleOrNull
        }

        data class SmokeCmd(
            val cmd: String,
            val width: Int? = null,
            val height: Int? = null,
            val fps: Int? = null,
            val paddingMs: Int? = null,
            val durationMs: Int? = null,
            val raw: JsonObject = JsonObject(emptyMap()),
        ) : ControlMessage()

        data class SmokeEvent(
            val event: String,
            val status: String,
            val detail: String? = null,
            val metrics: JsonObject? = null,
            val tsMs: Long = System.currentTimeMillis(),
            val cmd: String? = event,
            val scoSetupMs: Long? = null,
            val rmsDb: Double? = null,
            val peakDb: Double? = null,
            val micStartupMs: Long? = null,
            val error: String? = null,
        ) : ControlMessage()

        data class Unknown(val type: String, val raw: JsonObject) : ControlMessage()
    }

    /** Reads the sequence number from a frame made by [encodeVideoFrame] or [writeVideoHeader]. */
    fun videoSeq(frame: ByteArray, offset: Int = 0): Int =
        (frame[offset + 2].toInt() and 0xFF) or ((frame[offset + 3].toInt() and 0xFF) shl 8)

    /**
     * Writes the 16-byte video frame header directly into [out] at [offset] with zero allocations.
     * Callers with pre-reserved headroom before an Annex-B payload can frame in-place.
     */
    fun writeVideoHeader(
        out: ByteArray,
        offset: Int,
        flags: Int,
        seq: Int,
        timestampUs: Long,
        width: Int,
        height: Int,
    ) {
        out[offset] = TYPE_VIDEO.toByte()
        out[offset + 1] = (flags and 0xFF).toByte()
        writeU16Le(out, offset + 2, seq)
        writeU64Le(out, offset + 4, timestampUs)
        writeU16Le(out, offset + 12, width)
        writeU16Le(out, offset + 14, height)
    }

    /**
     * Encodes a 16-byte video frame header + Annex-B H.264 NALU payload.
     * Layout:
     *   [0]     = 0x01
     *   [1]     = flags (0x01=KEYFRAME, 0x02=SPS_PPS_ONLY)
     *   [2..3]  = u16 LE seq
     *   [4..11] = u64 LE timestampUs
     *   [12..13]= u16 LE width
     *   [14..15]= u16 LE height
     *   [16..]  = raw Annex-B payload
     */
    fun encodeVideoFrame(
        flags: Int,
        seq: Int,
        timestampUs: Long,
        width: Int,
        height: Int,
        payload: ByteArray,
        payloadOffset: Int = 0,
        payloadLength: Int = payload.size - payloadOffset,
    ): ByteArray {
        require(payloadOffset >= 0 && payloadLength >= 0 && payloadOffset + payloadLength <= payload.size) {
            "Invalid payload slice offset=$payloadOffset length=$payloadLength size=${payload.size}"
        }
        val out = ByteArray(VIDEO_HEADER_SIZE + payloadLength)
        writeVideoHeader(out, 0, flags, seq, timestampUs, width, height)
        if (payloadLength > 0) {
            System.arraycopy(payload, payloadOffset, out, VIDEO_HEADER_SIZE, payloadLength)
        }
        return out
    }

    fun decodeVideoFrame(bytes: ByteArray): VideoFrame {
        require(bytes.size >= VIDEO_HEADER_SIZE) {
            "Video frame too short: ${bytes.size} < $VIDEO_HEADER_SIZE"
        }
        val type = bytes[0].toInt() and 0xFF
        require(type == TYPE_VIDEO) { "Unexpected video frame type: 0x${type.toString(16)}" }
        val flags = bytes[1].toInt() and 0xFF
        val seq = readU16Le(bytes, 2)
        val timestampUs = readU64Le(bytes, 4)
        val width = readU16Le(bytes, 12)
        val height = readU16Le(bytes, 14)
        val payload = bytes.copyOfRange(VIDEO_HEADER_SIZE, bytes.size)
        return VideoFrame(
            flags = flags,
            seq = seq,
            timestampUs = timestampUs,
            width = width,
            height = height,
            payload = payload,
        )
    }

    /**
     * Encodes a 16-byte audio frame header + PCM S16LE payload.
     * Layout:
     *   [0]     = 0x02
     *   [1]     = streamId (1=MEDIA, 2=SPEECH, 3=SYSTEM)
     *   [2]     = codec (0=PCM_S16LE)
     *   [3]     = flags (0x01=DUCK, 0x02=END, 0x04=STEREO)
     *   [4..7]  = u32 LE sampleRate
     *   [8..15] = u64 LE timestampUs
     *   [16..]  = Int16 LE PCM bytes
     */
    fun encodeAudioFrame(
        streamId: Int,
        codec: Int = AUDIO_CODEC_PCM_S16LE,
        flags: Int,
        sampleRate: Int,
        timestampUs: Long,
        pcmPayload: ByteArray,
        payloadOffset: Int = 0,
        payloadLength: Int = pcmPayload.size - payloadOffset,
    ): ByteArray {
        require(payloadOffset >= 0 && payloadLength >= 0 && payloadOffset + payloadLength <= pcmPayload.size) {
            "Invalid PCM slice offset=$payloadOffset length=$payloadLength size=${pcmPayload.size}"
        }
        val out = ByteArray(AUDIO_HEADER_SIZE + payloadLength)
        out[0] = TYPE_AUDIO.toByte()
        out[1] = (streamId and 0xFF).toByte()
        out[2] = (codec and 0xFF).toByte()
        out[3] = (flags and 0xFF).toByte()
        writeU32Le(out, 4, sampleRate.toLong())
        writeU64Le(out, 8, timestampUs)
        if (payloadLength > 0) {
            System.arraycopy(pcmPayload, payloadOffset, out, AUDIO_HEADER_SIZE, payloadLength)
        }
        return out
    }

    fun encodeAudioFrameFromShorts(
        streamId: Int,
        flags: Int,
        sampleRate: Int,
        timestampUs: Long,
        samples: ShortArray,
        sampleOffset: Int = 0,
        sampleCount: Int = samples.size - sampleOffset,
    ): ByteArray {
        require(sampleOffset >= 0 && sampleCount >= 0 && sampleOffset + sampleCount <= samples.size) {
            "Invalid sample slice offset=$sampleOffset count=$sampleCount size=${samples.size}"
        }
        val out = ByteArray(AUDIO_HEADER_SIZE + sampleCount * 2)
        out[0] = TYPE_AUDIO.toByte()
        out[1] = (streamId and 0xFF).toByte()
        out[2] = AUDIO_CODEC_PCM_S16LE.toByte()
        out[3] = (flags and 0xFF).toByte()
        writeU32Le(out, 4, sampleRate.toLong())
        writeU64Le(out, 8, timestampUs)
        var dst = AUDIO_HEADER_SIZE
        for (i in sampleOffset until (sampleOffset + sampleCount)) {
            val s = samples[i].toInt()
            out[dst] = (s and 0xFF).toByte()
            out[dst + 1] = ((s ushr 8) and 0xFF).toByte()
            dst += 2
        }
        return out
    }

    fun decodeAudioFrame(bytes: ByteArray): AudioFrame {
        require(bytes.size >= AUDIO_HEADER_SIZE) {
            "Audio frame too short: ${bytes.size} < $AUDIO_HEADER_SIZE"
        }
        val type = bytes[0].toInt() and 0xFF
        require(type == TYPE_AUDIO) { "Unexpected audio frame type: 0x${type.toString(16)}" }
        val streamId = bytes[1].toInt() and 0xFF
        val codec = bytes[2].toInt() and 0xFF
        val flags = bytes[3].toInt() and 0xFF
        val sampleRate = readU32Le(bytes, 4).toInt()
        val timestampUs = readU64Le(bytes, 8)
        val pcmPayload = bytes.copyOfRange(AUDIO_HEADER_SIZE, bytes.size)
        return AudioFrame(
            streamId = streamId,
            codec = codec,
            flags = flags,
            sampleRate = sampleRate,
            timestampUs = timestampUs,
            pcmPayload = pcmPayload,
        )
    }

    /**
     * Encodes a binary multi-touch payload.
     * Layout:
     *   [0] = 0x10
     *   [1] = action (0=DOWN, 1=UP, 2=MOVE, 3=PDOWN, 4=PUP, 5=CANCEL)
     *   [2] = actionIndex
     *   [3] = pointerCount (1..5)
     *   Per pointer (8B LE): u16 pointerId, u16 xNorm (0..65535), u16 yNorm (0..65535), u16 reserved
     */
    fun encodeTouchEvent(event: TouchEvent): ByteArray {
        val count = event.pointers.size
        require(count in 1..MAX_TOUCH_POINTERS) {
            "Touch pointerCount must be in 1..$MAX_TOUCH_POINTERS, got $count"
        }
        require(event.action in TOUCH_ACTION_DOWN..TOUCH_ACTION_CANCEL) {
            "Invalid touch action: ${event.action}"
        }
        val out = ByteArray(TOUCH_HEADER_SIZE + count * TOUCH_POINTER_SIZE)
        out[0] = TYPE_TOUCH.toByte()
        out[1] = (event.action and 0xFF).toByte()
        out[2] = (event.actionIndex and 0xFF).toByte()
        out[3] = (count and 0xFF).toByte()
        var offset = TOUCH_HEADER_SIZE
        for (p in event.pointers) {
            writeU16Le(out, offset, p.pointerId)
            writeU16Le(out, offset + 2, p.xNorm)
            writeU16Le(out, offset + 4, p.yNorm)
            writeU16Le(out, offset + 6, p.reserved)
            offset += TOUCH_POINTER_SIZE
        }
        return out
    }

    fun decodeTouchEvent(bytes: ByteArray): TouchEvent {
        require(bytes.size >= TOUCH_HEADER_SIZE + TOUCH_POINTER_SIZE) {
            "Touch event too short: ${bytes.size}"
        }
        val type = bytes[0].toInt() and 0xFF
        require(type == TYPE_TOUCH) { "Unexpected touch frame type: 0x${type.toString(16)}" }
        val action = bytes[1].toInt() and 0xFF
        require(action in TOUCH_ACTION_DOWN..TOUCH_ACTION_CANCEL) {
            "Invalid touch action: $action"
        }
        val actionIndex = bytes[2].toInt() and 0xFF
        val pointerCount = bytes[3].toInt() and 0xFF
        require(pointerCount in 1..MAX_TOUCH_POINTERS) {
            "Invalid pointerCount: $pointerCount (expected 1..$MAX_TOUCH_POINTERS)"
        }
        val expectedBytes = TOUCH_HEADER_SIZE + pointerCount * TOUCH_POINTER_SIZE
        require(bytes.size >= expectedBytes) {
            "Touch payload truncated: ${bytes.size} < $expectedBytes"
        }
        val pointers = ArrayList<TouchPointer>(pointerCount)
        var offset = TOUCH_HEADER_SIZE
        for (i in 0 until pointerCount) {
            pointers.add(
                TouchPointer(
                    pointerId = readU16Le(bytes, offset),
                    xNorm = readU16Le(bytes, offset + 2),
                    yNorm = readU16Le(bytes, offset + 4),
                    reserved = readU16Le(bytes, offset + 6),
                )
            )
            offset += TOUCH_POINTER_SIZE
        }
        return TouchEvent(action = action, actionIndex = actionIndex, pointers = pointers)
    }

    /**
     * Stream-level framing helper for the Control Bidi Stream: [msgType: u8][len: u32 LE][payload].
     */
    fun encodeBidiEnvelope(msgType: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(5 + payload.size)
        out[0] = (msgType and 0xFF).toByte()
        writeU32Le(out, 1, payload.size.toLong())
        System.arraycopy(payload, 0, out, 5, payload.size)
        return out
    }

    /**
     * Stream-level framing helper for the Video Uni Stream: [len: u32 LE][videoFrame].
     */
    fun encodeVideoUniEnvelope(videoFrame: ByteArray): ByteArray {
        val out = ByteArray(4 + videoFrame.size)
        writeU32Le(out, 0, videoFrame.size.toLong())
        System.arraycopy(videoFrame, 0, out, 4, videoFrame.size)
        return out
    }

    fun encodeControlMessage(message: ControlMessage): ByteArray {
        val obj: JsonObject = when (message) {
            is ControlMessage.Hello -> buildJsonObject {
                put("type", "hello")
                put("role", message.role)
                put("version", message.version)
                message.extra.forEach { (k, v) ->
                    if (k != "type" && k != "role" && k != "version") put(k, v)
                }
            }
            is ControlMessage.Config -> buildJsonObject {
                put("type", "config")
                message.width?.let { put("width", it) }
                message.height?.let { put("height", it) }
                message.fps?.let { put("fps", it) }
                message.audioMode?.let { put("audioMode", it) }
                message.videoPreset?.let { put("videoPreset", it) }
                message.virtualIp?.let { put("virtualIp", it) }
                message.hfpPaddingMs?.let { put("hfpPaddingMs", it) }
                message.nightMode?.let { put("nightMode", it) }
                message.transport?.let { put("transport", it) }
            }
            is ControlMessage.PhoneStatus -> buildJsonObject {
                put("type", "phone_status")
                put("thermal", message.thermal)
            }
            is ControlMessage.IdrRequest -> buildJsonObject {
                put("type", "idr_request")
                message.reason?.let { put("reason", it) }
            }
            is ControlMessage.Ping -> buildJsonObject {
                put("type", "ping")
                put("clientTsMs", message.ts)
                put("ts", message.ts)
                message.seq?.let { put("seq", it) }
            }
            is ControlMessage.Pong -> buildJsonObject {
                put("type", "pong")
                put("clientTsMs", message.ts)
                put("serverTsMs", message.serverTs)
                put("ts", message.ts)
                put("serverTs", message.serverTs)
                message.seq?.let { put("seq", it) }
                message.videoSeq?.let { put("videoSeq", it) }
            }
            is ControlMessage.Telemetry -> buildJsonObject {
                put("type", "telemetry")
                message.payload.forEach { (k, v) ->
                    if (k != "type") put(k, v)
                }
            }
            is ControlMessage.SmokeCmd -> buildJsonObject {
                put("type", "smoke_cmd")
                put("cmd", message.cmd)
                message.width?.let { put("width", it) }
                message.height?.let { put("height", it) }
                message.fps?.let { put("fps", it) }
                message.paddingMs?.let { put("paddingMs", it) }
                message.durationMs?.let { put("durationMs", it) }
            }
            is ControlMessage.SmokeEvent -> buildJsonObject {
                put("type", "smoke_event")
                put("event", message.event)
                message.cmd?.let { put("cmd", it) }
                put("status", message.status)
                message.detail?.let { put("detail", it) }
                message.scoSetupMs?.let { put("scoSetupMs", it) }
                message.rmsDb?.let { put("rmsDb", it) }
                message.peakDb?.let { put("peakDb", it) }
                message.micStartupMs?.let { put("micStartupMs", it) }
                message.error?.let { put("error", it) }
                message.metrics?.let { put("metrics", it) }
                put("tsMs", message.tsMs)
            }
            is ControlMessage.Unknown -> message.raw
        }
        return obj.toString().toByteArray(Charsets.UTF_8)
    }

    fun decodeControlMessage(jsonUtf8: ByteArray): ControlMessage {
        val text = jsonUtf8.toString(Charsets.UTF_8)
        val root: JsonObject = json.parseToJsonElement(text).jsonObject
        val type = root["type"]?.jsonPrimitive?.content ?: ""
        return when (type) {
            "hello" -> ControlMessage.Hello(
                role = root["role"]?.jsonPrimitive?.content ?: "unknown",
                version = root["version"]?.jsonPrimitive?.content ?: "0",
                extra = root,
            )
            "config" -> ControlMessage.Config(
                width = root["width"]?.jsonPrimitive?.intOrNull,
                height = root["height"]?.jsonPrimitive?.intOrNull,
                fps = root["fps"]?.jsonPrimitive?.intOrNull,
                audioMode = root["audioMode"]?.jsonPrimitive?.content,
                videoPreset = root["videoPreset"]?.jsonPrimitive?.content,
                virtualIp = root["virtualIp"]?.jsonPrimitive?.content,
                hfpPaddingMs = root["hfpPaddingMs"]?.jsonPrimitive?.intOrNull,
                nightMode = root["nightMode"]?.jsonPrimitive?.booleanOrNull,
                viewport = (root["viewport"] as? JsonObject)?.let {
                    Viewport.of(
                        it["width"]?.jsonPrimitive?.intOrNull,
                        it["height"]?.jsonPrimitive?.intOrNull,
                        it["dpr"]?.jsonPrimitive?.doubleOrNull,
                    )
                },
                transport = root["transport"]?.jsonPrimitive?.content,
            )
            "phone_status" -> ControlMessage.PhoneStatus(root["thermal"]?.jsonPrimitive?.intOrNull ?: 0)
            "idr_request" -> ControlMessage.IdrRequest(
                reason = root["reason"]?.jsonPrimitive?.content,
            )
            "ping" -> ControlMessage.Ping(
                ts = root["clientTsMs"]?.jsonPrimitive?.longOrNull
                    ?: root["ts"]?.jsonPrimitive?.longOrNull
                    ?: 0L,
                seq = root["seq"]?.jsonPrimitive?.longOrNull,
            )
            "pong" -> ControlMessage.Pong(
                ts = root["clientTsMs"]?.jsonPrimitive?.longOrNull
                    ?: root["ts"]?.jsonPrimitive?.longOrNull
                    ?: 0L,
                serverTs = root["serverTsMs"]?.jsonPrimitive?.longOrNull
                    ?: root["serverTs"]?.jsonPrimitive?.longOrNull
                    ?: 0L,
                seq = root["seq"]?.jsonPrimitive?.longOrNull,
                videoSeq = root["videoSeq"]?.jsonPrimitive?.intOrNull,
            )
            "telemetry" -> ControlMessage.Telemetry(payload = root)
            "smoke_cmd" -> ControlMessage.SmokeCmd(
                cmd = root["cmd"]?.jsonPrimitive?.content ?: "",
                width = root["width"]?.jsonPrimitive?.intOrNull,
                height = root["height"]?.jsonPrimitive?.intOrNull,
                fps = root["fps"]?.jsonPrimitive?.intOrNull,
                paddingMs = root["paddingMs"]?.jsonPrimitive?.intOrNull,
                durationMs = root["durationMs"]?.jsonPrimitive?.intOrNull,
                raw = root,
            )
            "smoke_event" -> ControlMessage.SmokeEvent(
                event = root["event"]?.jsonPrimitive?.content
                    ?: root["cmd"]?.jsonPrimitive?.content
                    ?: "",
                status = root["status"]?.jsonPrimitive?.content ?: "",
                detail = root["detail"]?.jsonPrimitive?.content,
                metrics = root["metrics"] as? JsonObject,
                tsMs = root["tsMs"]?.jsonPrimitive?.longOrNull ?: 0L,
                cmd = root["cmd"]?.jsonPrimitive?.content,
                scoSetupMs = root["scoSetupMs"]?.jsonPrimitive?.longOrNull,
                rmsDb = root["rmsDb"]?.jsonPrimitive?.doubleOrNull,
                peakDb = root["peakDb"]?.jsonPrimitive?.doubleOrNull,
                micStartupMs = root["micStartupMs"]?.jsonPrimitive?.longOrNull,
                error = root["error"]?.jsonPrimitive?.content,
            )
            else -> ControlMessage.Unknown(type = type, raw = root)
        }
    }

    internal fun writeU16Le(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = (value and 0xFF).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    internal fun readU16Le(buf: ByteArray, offset: Int): Int {
        return (buf[offset].toInt() and 0xFF) or
            ((buf[offset + 1].toInt() and 0xFF) shl 8)
    }

    internal fun writeU32Le(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = (value and 0xFFL).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
    }

    internal fun readU32Le(buf: ByteArray, offset: Int): Long {
        return (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24)
    }

    internal fun writeU64Le(buf: ByteArray, offset: Int, value: Long) {
        buf[offset] = (value and 0xFFL).toByte()
        buf[offset + 1] = ((value ushr 8) and 0xFFL).toByte()
        buf[offset + 2] = ((value ushr 16) and 0xFFL).toByte()
        buf[offset + 3] = ((value ushr 24) and 0xFFL).toByte()
        buf[offset + 4] = ((value ushr 32) and 0xFFL).toByte()
        buf[offset + 5] = ((value ushr 40) and 0xFFL).toByte()
        buf[offset + 6] = ((value ushr 48) and 0xFFL).toByte()
        buf[offset + 7] = ((value ushr 56) and 0xFFL).toByte()
    }

    internal fun readU64Le(buf: ByteArray, offset: Int): Long {
        return (buf[offset].toLong() and 0xFFL) or
            ((buf[offset + 1].toLong() and 0xFFL) shl 8) or
            ((buf[offset + 2].toLong() and 0xFFL) shl 16) or
            ((buf[offset + 3].toLong() and 0xFFL) shl 24) or
            ((buf[offset + 4].toLong() and 0xFFL) shl 32) or
            ((buf[offset + 5].toLong() and 0xFFL) shl 40) or
            ((buf[offset + 6].toLong() and 0xFFL) shl 48) or
            ((buf[offset + 7].toLong() and 0xFFL) shl 56)
    }
}
