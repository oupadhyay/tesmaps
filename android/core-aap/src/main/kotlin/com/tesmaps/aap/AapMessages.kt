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
    const val MEDIA_STOP = 0x8002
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
    P720_PORTRAIT(6, 720, 1280),
    P1080_PORTRAIT(7, 1080, 1920),
}

data class AapVideoConfig(
    val resolution: AapResolution = AapResolution.P1080,
    val fps: Int = 60,
    /** Higher values make the Android Auto interface larger. */
    val density: Int = 200,
    /**
     * The part of the video that Android Auto draws in, centered between black margins. Its sizes are fixed, so this
     * is how it fits other shapes. Touches count from the corner of this part, not of the whole video.
     */
    val width: Int = resolution.width,
    val height: Int = resolution.height,
) {
    companion object {
        /** Android Auto 18 shows no keyboard on a smaller screen than this, in dp (measured by cfraz89/slipstream). */
        private const val KEYBOARD_WIDTH_DP = 800
        private const val KEYBOARD_HEIGHT_DP = 432
        private const val KEYBOARD_PORTRAIT_WIDTH_DP = 768
        private const val KEYBOARD_PORTRAIT_HEIGHT_DP = 1006

        /**
         * Fills a screen of [viewWidth] by [viewHeight], with the interface as large as on a 16:9 screen of the same
         * height. [lines] is 720 or 1080.
         *
         * When [capWidth] and [capHeight] are provided for `1080p`, scales the active picture down to fit the
         * car display's actual physical pixels (never below `720p` short-edge) so Android Auto avoids rendering
         * and encoding extra pixels that the browser immediately downscales.
         */
        fun fit(
            lines: Int,
            fps: Int,
            viewWidth: Int,
            viewHeight: Int,
            capWidth: Int? = null,
            capHeight: Int? = null,
        ): AapVideoConfig {
            val aspect = (viewWidth.toDouble() / viewHeight).coerceIn(0.4, 3.0)
            val portrait = aspect < 1
            val frame = when {
                lines == 720 -> if (portrait) AapResolution.P720_PORTRAIT else AapResolution.P720
                else -> if (portrait) AapResolution.P1080_PORTRAIT else AapResolution.P1080
            }
            // Multiples of 4, so that both margins of a pair are even.
            fun size(value: Double, max: Int) = (Math.round(value / 4).toInt() * 4).coerceAtMost(max)
            val fullWidth = size(frame.height * aspect, frame.width)
            val fullHeight = size(frame.width / aspect, frame.height)
            val (width, height) = if (
                lines > 720 &&
                capWidth != null &&
                capHeight != null &&
                capWidth > 0 &&
                capHeight > 0
            ) {
                val nativeScale = minOf(1.0, capWidth.toDouble() / fullWidth, capHeight.toDouble() / fullHeight)
                val minScale = minOf(1.0, 720.0 / minOf(fullWidth, fullHeight))
                val scale = maxOf(nativeScale, minScale)
                size(fullWidth * scale, frame.width) to size(fullHeight * scale, frame.height)
            } else {
                fullWidth to fullHeight
            }
            val density = minOf(
                200 * height / minOf(frame.width, frame.height),
                width * 160 / if (portrait) KEYBOARD_PORTRAIT_WIDTH_DP else KEYBOARD_WIDTH_DP,
                height * 160 / if (portrait) KEYBOARD_PORTRAIT_HEIGHT_DP else KEYBOARD_HEIGHT_DP,
            )
            return AapVideoConfig(frame, fps, density, width, height)
        }
    }
}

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
            int(3, video.resolution.width - video.width)
            int(4, video.resolution.height - video.height)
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
