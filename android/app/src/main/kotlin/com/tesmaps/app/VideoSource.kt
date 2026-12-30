package com.tesmaps.app

import com.tesmaps.aap.AapMicrophone
import com.tesmaps.aap.AapSession
import com.tesmaps.aap.AapVideoConfig
import com.tesmaps.aap.HeadUnitIdentity
import com.tesmaps.net.WireFormat
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

enum class VideoSourceKind(val id: String, val label: String) {
    ANDROID_AUTO("android_auto", "Android Auto"),
    TEST_PATTERN("test_pattern", "Test pattern");

    companion object {
        fun fromId(id: String?): VideoSourceKind = entries.firstOrNull { it.id == id } ?: TEST_PATTERN
    }
}

/** Produces encoded wire frames for the browser and takes its touches. */
interface VideoSource {
    fun start(): Boolean
    fun stop()
    fun requestIdr()
    fun onTouch(event: WireFormat.TouchEvent)
    fun setNightMode(night: Boolean) {}
}

/**
 * Android Auto on this phone, through its own head unit server. Reconnects by itself after an error, but not after
 * the user leaves Android Auto from its screen.
 */
class AndroidAutoSource(
    private val identityDir: File,
    private val config: AapVideoConfig,
    private val microphone: AapMicrophone,
    private val onEncodedWireFrame: (wireFrame: ByteArray, isKeyframe: Boolean) -> Unit = { _, _ -> },
    private val onStatus: (message: String, health: StageHealth) -> Unit,
    private val onTouchSent: (delayMs: Double) -> Unit,
    @Volatile private var night: Boolean,
    private val onEncodedWireFrameSlice: (buffer: ByteArray, offset: Int, length: Int, isKeyframe: Boolean) -> Unit = { buf, off, len, kf ->
        onEncodedWireFrame(buf.copyOfRange(off, off + len), kf)
    },
) : VideoSource {
    private val stopped = CountDownLatch(1)
    private val sequence = AtomicInteger()

    @Volatile private var session: AapSession? = null

    override fun start(): Boolean {
        val identity = try {
            HeadUnitIdentity.load(identityDir)
        } catch (t: Throwable) {
            onStatus("Head unit certificate is not usable: ${t.message}", StageHealth.ERROR)
            return false
        }
        if (identity == null) {
            onStatus("No head unit certificate. Run tools/fetch-aa-identity.ps1", StageHealth.ERROR)
            return false
        }
        Thread({ run(identity) }, "tesmaps-aa-source").apply { isDaemon = true }.start()
        return true
    }

    private fun run(identity: HeadUnitIdentity) {
        // Android Auto serves one head unit at a time, so let an earlier source say goodbye first.
        synchronized(turn) {
            while (stopped.count > 0) {
                if (!runSession(identity)) return
                stopped.await(RETRY_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    /**
     * Zero-copy video delivery: writes the 16-byte [WireFormat] header in-place into the reserved
     * headroom before [payloadOffset] and forwards the slice without allocating a new [ByteArray].
     */
    internal fun deliverVideoBuffer(
        buffer: ByteArray,
        payloadOffset: Int,
        payloadLength: Int,
        timestampUs: Long,
        isKeyframe: Boolean,
    ) {
        val flags = if (isKeyframe) WireFormat.FLAG_VIDEO_KEYFRAME else 0
        val seq = sequence.getAndIncrement() and 0xFFFF
        if (payloadOffset >= WireFormat.VIDEO_HEADER_SIZE) {
            val headerOffset = payloadOffset - WireFormat.VIDEO_HEADER_SIZE
            WireFormat.writeVideoHeader(
                out = buffer,
                offset = headerOffset,
                flags = flags,
                seq = seq,
                timestampUs = timestampUs,
                // Smaller than the video itself: the page shows only this part.
                width = config.width,
                height = config.height,
            )
            onEncodedWireFrameSlice(buffer, headerOffset, payloadLength + WireFormat.VIDEO_HEADER_SIZE, isKeyframe)
        } else {
            val frame = WireFormat.encodeVideoFrame(
                flags = flags,
                seq = seq,
                timestampUs = timestampUs,
                width = config.width,
                height = config.height,
                payload = buffer,
                payloadOffset = payloadOffset,
                payloadLength = payloadLength,
            )
            onEncodedWireFrameSlice(frame, 0, frame.size, isKeyframe)
        }
    }

    /** Returns false if the session must not be retried. */
    private fun runSession(identity: HeadUnitIdentity): Boolean {
        val ended = CountDownLatch(1)
        var retry = true
        var videoSeen = false
        val current = AapSession(
            identity,
            config,
            object : AapSession.Listener {
                override fun onStatus(message: String) {
                    if (!videoSeen) onStatus(message, StageHealth.PENDING)
                }

                override fun onVideoBuffer(
                    buffer: ByteArray,
                    payloadOffset: Int,
                    payloadLength: Int,
                    timestampUs: Long,
                    isKeyframe: Boolean,
                ) {
                    if (!videoSeen) {
                        videoSeen = true
                        onStatus("Android Auto is streaming", StageHealth.OK)
                    }
                    deliverVideoBuffer(buffer, payloadOffset, payloadLength, timestampUs, isKeyframe)
                }

                override fun onVideo(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) {
                    if (!videoSeen) {
                        videoSeen = true
                        onStatus("Android Auto is streaming", StageHealth.OK)
                    }
                    val frame = WireFormat.encodeVideoFrame(
                        flags = if (isKeyframe) WireFormat.FLAG_VIDEO_KEYFRAME else 0,
                        seq = sequence.getAndIncrement() and 0xFFFF,
                        timestampUs = timestampUs,
                        // Smaller than the video itself: the page shows only this part.
                        width = config.width,
                        height = config.height,
                        payload = annexB,
                    )
                    onEncodedWireFrameSlice(frame, 0, frame.size, isKeyframe)
                }

                override fun onTouchSent(delayMs: Double) = this@AndroidAutoSource.onTouchSent(delayMs)

                override fun onEnded(reason: String, byUser: Boolean) {
                    retry = !byUser
                    if (stopped.count > 0) {
                        val next = if (byUser) "Tap Android Auto to start it again" else "Retrying"
                        onStatus("$reason. $next", if (byUser) StageHealth.OFF else StageHealth.ERROR)
                    }
                    ended.countDown()
                }
            },
            microphone = microphone,
            nightMode = night,
        )
        session = current
        current.setNightMode(night) // It may have changed before the session was published.
        current.start()
        if (stopped.count == 0L) current.stop() // stop() came before the session was published.
        ended.await()
        session = null
        return retry
    }

    override fun stop() {
        stopped.countDown()
        session?.stop()
    }

    override fun requestIdr() {
        session?.requestKeyframe()
    }

    override fun onTouch(event: WireFormat.TouchEvent) {
        session?.sendTouch(event)
    }

    override fun setNightMode(night: Boolean) {
        this.night = night
        session?.setNightMode(night)
    }

    private companion object {
        const val RETRY_MS = 5_000L
        val turn = Any()
    }
}
