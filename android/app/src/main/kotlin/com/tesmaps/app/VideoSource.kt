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

/** Takes each new wire frame, on the producer's thread. The producer gets every frame back through [VideoCredits]. */
typealias WireFrameSink = (wireFrame: ByteArray, isKeyframe: Boolean, producer: VideoProducer) -> Unit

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
 * Makes the kernel acknowledge Android Auto's data at once.
 *
 * Android Auto writes a frame above 16 KB in several pieces, and its side of the connection seems to use Nagle's
 * algorithm: the last piece waits until the first one is acknowledged. Our kernel holds that back for up to 40 ms,
 * because the connection carries short messages both ways. Each such frame comes late, and the picture jerks.
 * `core-aap/quickack` measures it.
 *
 * The option does not stay on, so it is set after each read.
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

    class KernelOption(socket: Socket) : Option {
        // A second descriptor of the same socket: Android has no public way to the first one.
        private val descriptor: ParcelFileDescriptor? = runCatching { ParcelFileDescriptor.fromSocket(socket) }.getOrNull()

        override fun set() =
            Os.setsockoptInt(checkNotNull(descriptor).fileDescriptor, OsConstants.IPPROTO_TCP, TCP_QUICKACK, 1)

        override fun close() {
            descriptor?.close()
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
    private val onEncodedWireFrame: WireFrameSink,
    private val onStatus: (message: String, health: StageHealth) -> Unit,
    private val onTouchSent: (delayMs: Double) -> Unit,
    @Volatile private var night: Boolean,
    /** Quick acknowledgements follow it at once. Flow control stays as it is when this source is made. */
    private val tuning: () -> Tuning,
    private val quickAckOption: (Socket) -> QuickAck.Option = QuickAck::KernelOption,
) : VideoSource {
    private val stopped = CountDownLatch(1)
    private val sequence = AtomicInteger()
    private val flowControl = Flag.FLOW in tuning()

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

                override fun onWireFrame(frame: ByteArray, timestampUs: Long, isKeyframe: Boolean) {
                    // The goodbye takes a moment. The page may already get frames from the next source.
                    if (stopped.count == 0L) return producer.onVideoDelivered(1)
                    if (!videoSeen) {
                        videoSeen = true
                        onStatus("Android Auto is streaming", StageHealth.OK)
                    }
                    WireFormat.setVideoSeq(frame, sequence.getAndIncrement() and 0xFFFF)
                    onEncodedWireFrame(frame, isKeyframe, producer)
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
        // For each session, so that a restarted one gets no credit for frames of the last.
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

    internal fun newSession(identity: HeadUnitIdentity, listener: AapSession.Listener) = AapSession(
        identity,
        config,
        listener,
        microphone = microphone,
        nightMode = night,
        flowControl = flowControl,
        readHook = { socket -> QuickAck(quickAckOption(socket)) { Flag.QUICK_ACK in tuning() } },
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
