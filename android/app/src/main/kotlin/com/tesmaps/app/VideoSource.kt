package com.tesmaps.app

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.tesmaps.aap.AapMicrophone
import com.tesmaps.aap.AapSession
import com.tesmaps.aap.AapVideoConfig
import com.tesmaps.aap.HeadUnitIdentity
import com.tesmaps.net.WireFormat
import java.io.Closeable
import java.io.File
import java.net.Socket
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

/**
 * Zero-copy wire frame sink invoked on the producer's thread with a reusable buffer slice.
 * The [producer] receives every accepted or refused frame back via [VideoCredits].
 */
typealias WireFrameSliceSink = (
    buffer: ByteArray,
    offset: Int,
    length: Int,
    isKeyframe: Boolean,
    producer: VideoProducer,
) -> Unit

/** Produces encoded wire frames for the browser and takes its touches. */
interface VideoSource {
    fun start(): Boolean
    fun stop()
    fun requestIdr()
    fun onTouch(event: WireFormat.TouchEvent)
    fun setNightMode(night: Boolean) {}

    /** The most frames per second worth making now. Takes effect without a restart of the stream. */
    fun setMaxFps(fps: Int) {}
}

/**
 * Makes the kernel acknowledge Android Auto's data at once (`Flag.QUICK_ACK`).
 *
 * Android Auto writes a frame above 16 KB in several pieces, and its side of the connection can wait on a delayed
 * TCP ACK for up to 40 ms. Linux clears `TCP_QUICKACK` after each ACK, so this re-arms it after every read when on.
 */
class QuickAck(private val socket: Option, private val isOn: () -> Boolean) : AapSession.ReadHook {
    /** The option on one socket. */
    interface Option : Closeable {
        fun set()
    }

    @Volatile private var works = true

    override fun afterRead() {
        if (!works || !isOn()) return
        try {
            socket.set()
        } catch (t: Exception) {
            works = false
            Log.w("QuickAck", "Android Auto's data is not acknowledged at once: ${t.message}")
        }
    }

    override fun close() {
        works = false
        socket.close()
    }

    class KernelOption internal constructor(
        private var descriptor: ParcelFileDescriptor?,
        private val applyQuickAck: (java.io.FileDescriptor?) -> Unit = { fd ->
            if (fd != null) Os.setsockoptInt(fd, OsConstants.IPPROTO_TCP, TCP_QUICKACK, 1)
        },
    ) : Option {
        // A second descriptor of the same socket: Android has no public way to the first one.
        constructor(socket: Socket) : this(
            descriptor = try {
                ParcelFileDescriptor.fromSocket(socket)
            } catch (_: Throwable) {
                null
            },
        )

        private var closed = false

        @Synchronized
        override fun set() {
            if (closed) return
            val fd = descriptor ?: return
            applyQuickAck(fd.fileDescriptor)
        }

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            val fd = descriptor
            descriptor = null
            fd?.close()
        }
    }

    private companion object {
        /** From linux/tcp.h. [OsConstants] does not have it. */
        const val TCP_QUICKACK = 12
    }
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
    /** Quick acknowledgements follow changes live; session-init flags (`flow`, `aap_window`, `aes128`) apply per session. */
    private val tuning: () -> Tuning = { Tuning() },
    private val quickAckOption: (Socket) -> QuickAck.Option = QuickAck::KernelOption,
    private val onEncodedWireFrameSlice: WireFrameSliceSink = { buf, off, len, kf, producer ->
        onEncodedWireFrame(buf.copyOfRange(off, off + len), kf)
        producer.onVideoDelivered(1)
    },
) : VideoSource {
    private val stopped = CountDownLatch(1)
    private val sequence = AtomicInteger()

    @Volatile private var session: AapSession? = null
    @Volatile private var maxFps = config.fps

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
            var failures = 0
            while (stopped.count > 0) {
                val worked = runSession(identity) ?: return
                failures = if (worked) 0 else failures + 1
                stopped.await(retryDelayMs(failures), TimeUnit.MILLISECONDS)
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
        producer: VideoProducer = NOOP_PRODUCER,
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
            onEncodedWireFrameSlice(buffer, headerOffset, payloadLength + WireFormat.VIDEO_HEADER_SIZE, isKeyframe, producer)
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
            onEncodedWireFrameSlice(frame, 0, frame.size, isKeyframe, producer)
        }
    }

    /** Returns whether the session brought video, or null if it must not be retried. */
    private fun runSession(identity: HeadUnitIdentity): Boolean? {
        val ended = CountDownLatch(1)
        var retry = true
        var videoSeen = false
        lateinit var producer: VideoProducer
        val current = newSession(
            identity,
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
                    // The goodbye takes a moment. The page may already get frames from the next source.
                    if (stopped.count == 0L) {
                        producer.onVideoDelivered(1)
                        return
                    }
                    if (!videoSeen) {
                        videoSeen = true
                        onStatus("Android Auto is streaming", StageHealth.OK)
                    }
                    deliverVideoBuffer(buffer, payloadOffset, payloadLength, timestampUs, isKeyframe, producer)
                }

                override fun onVideo(annexB: ByteArray, timestampUs: Long, isKeyframe: Boolean) {
                    if (stopped.count == 0L) {
                        producer.onVideoDelivered(1)
                        return
                    }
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
                    onEncodedWireFrameSlice(frame, 0, frame.size, isKeyframe, producer)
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
        )
        // One producer per session so a restarted session never receives credit for frames of an earlier one.
        producer = VideoProducer(current::onVideoDelivered)
        session = current
        current.setMaxFps(maxFps)
        current.setNightMode(night) // It may have changed before the session was published.
        current.start()
        if (stopped.count == 0L) current.stop() // stop() came before the session was published.
        ended.await()
        session = null
        return if (retry) videoSeen else null
    }

    internal fun newSession(identity: HeadUnitIdentity, listener: AapSession.Listener): AapSession = AapSession(
        identity = identity,
        video = config,
        listener = listener,
        microphone = microphone,
        nightMode = night,
        options = tuning().toAapOptions(
            readHook = { socket -> QuickAck(quickAckOption(socket)) { Flag.QUICK_ACK in tuning() } },
        ),
    )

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

    override fun setMaxFps(fps: Int) {
        maxFps = fps
        session?.setMaxFps(fps)
    }

    override fun setNightMode(night: Boolean) {
        this.night = night
        session?.setNightMode(night)
    }

    internal companion object {
        private val turn = Any()
        private val NOOP_PRODUCER = VideoProducer {}

        /**
         * Android Auto often refuses the first session after another one for about a second. Later tries mean that its
         * head unit server is off, which only the user can change.
         */
        fun retryDelayMs(failures: Int): Long = when (failures) {
            0, 1 -> 1_000L
            2 -> 2_000L
            else -> 5_000L
        }
    }
}
