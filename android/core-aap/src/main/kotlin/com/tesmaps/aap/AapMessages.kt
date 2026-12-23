package com.tesmaps.aap

/** Message ids from the aasdk protobuf definitions. Ids above 0x7FFF are specific to the channel's service. */
internal object AapId {
    const val VERSION_REQUEST = 1
    const val VERSION_RESPONSE = 2
    const val ENCAPSULATED_SSL = 3
    const val AUTH_COMPLETE = 4
    const val SERVICE_DISCOVERY_REQUEST = 5
    const val SERVICE_DISCOVERY_RESPONSE = 6
    const val CHANNEL_OPEN_REQUEST = 7
    const val CHANNEL_OPEN_RESPONSE = 8
    const val PING_REQUEST = 11
    const val PING_RESPONSE = 12
    const val NAV_FOCUS_REQUEST = 13
    const val NAV_FOCUS_NOTIFICATION = 14
    const val BYEBYE_REQUEST = 15
    const val BYEBYE_RESPONSE = 16
    const val AUDIO_FOCUS_REQUEST = 18
    const val AUDIO_FOCUS_NOTIFICATION = 19

    const val MEDIA_DATA = 0
    const val MEDIA_CODEC_CONFIG = 1
    const val MEDIA_SETUP = 0x8000
    const val MEDIA_START = 0x8001
    const val MEDIA_CONFIG = 0x8003
    const val MEDIA_ACK = 0x8004
    const val MICROPHONE_REQUEST = 0x8005
    const val MICROPHONE_RESPONSE = 0x8006
    const val VIDEO_FOCUS_REQUEST = 0x8007
    const val VIDEO_FOCUS_NOTIFICATION = 0x8008

    const val SENSOR_REQUEST = 0x8001
    const val SENSOR_RESPONSE = 0x8002
    const val SENSOR_BATCH = 0x8003

    const val INPUT_REPORT = 0x8001
    const val KEY_BINDING_REQUEST = 0x8002
    const val KEY_BINDING_RESPONSE = 0x8003
}

/** The head unit chooses the channel numbers and announces them in service discovery. */
internal object AapChannel {
    const val SENSOR = 1
    const val VIDEO = 2
    const val INPUT = 3
    const val SYSTEM_AUDIO = 5
    const val MICROPHONE = 7
}

enum class AapResolution(internal val id: Int, val width: Int, val height: Int) {
    P720(2, 1280, 720),
    P1080(3, 1920, 1080),
}

data class AapVideoConfig(
    val resolution: AapResolution = AapResolution.P1080,
    val fps: Int = 60,
    /** Higher values make the Android Auto interface larger. */
    val density: Int = 200,
)

internal const val SENSOR_NIGHT_MODE = 10
internal const val SENSOR_DRIVING_STATUS = 13

/**
 * Only the system sound sink is announced, which Android Auto requires. Without a media or speech sink it plays
 * music and guidance on the phone, and the phone's Bluetooth link takes them to the car.
 * A microphone must be announced too, or the phone ends the setup with "No audio/mic".
 */
internal fun serviceDiscoveryResponse(video: AapVideoConfig): ByteArray = proto {
    fun service(channel: Int, field: Int, build: ProtoWriter.() -> Unit) = message(1) {
        int(1, channel)
        message(field, build)
    }

    fun ProtoWriter.pcm16kMono(field: Int) = message(field) {
        int(1, 16_000)
        int(2, 16)
        int(3, 1)
    }
    service(AapChannel.SENSOR, 2) {
        message(1) { int(1, SENSOR_DRIVING_STATUS) }
        message(1) { int(1, SENSOR_NIGHT_MODE) }
    }
    service(AapChannel.VIDEO, 3) {
        int(1, 3) // H.264 baseline
        message(4) {
            int(1, video.resolution.id)
            int(2, if (video.fps >= 60) 1 else 2)
            int(3, 0)
            int(4, 0)
            int(5, video.density)
            int(10, 3)
        }
        bool(5, true) // available while in a call
    }
    service(AapChannel.INPUT, 4) {
        message(2) {
            int(1, video.resolution.width)
            int(2, video.resolution.height)
            int(3, 1) // capacitive
        }
    }
    service(AapChannel.SYSTEM_AUDIO, 3) {
        int(1, 1) // PCM
        int(2, 2) // system sounds
        pcm16kMono(3)
    }
    service(AapChannel.MICROPHONE, 5) {
        int(1, 1)
        pcm16kMono(2)
    }
    int(6, 0) // left-hand drive
    string(14, "tesmaps")
    bool(15, false)
    message(16) {
        message(1) {
            int(1, 3_000)
            int(2, 1_000)
            int(3, 200)
            int(4, 5)
        }
    }
    message(17) {
        string(1, "tesmaps")
        string(2, "tesmaps")
        string(3, "2026")
        string(4, "tesmaps")
        string(5, "tesmaps")
        string(6, "tesmaps")
        string(7, "1")
        string(8, "0.1.0")
    }
}
