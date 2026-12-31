package com.tesmaps.telemetry

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Zero-allocation telemetry counters updated on hot media/network threads
 * and sampled by [TelemetryRecorder].
 */
class TelemetryCounters {
    val videoFramesEncoded = AtomicLong(0L)
    val videoFramesSent = AtomicLong(0L)
    val videoFramesDropped = AtomicLong(0L)
    val videoKeyframesSent = AtomicLong(0L)
    val videoBytesSent = AtomicLong(0L)

    val audioFramesSent = AtomicLong(0L)
    val audioBytesSent = AtomicLong(0L)

    val touchEventsReceived = AtomicLong(0L)
    val controlMessagesReceived = AtomicLong(0L)
    val controlMessagesSent = AtomicLong(0L)
    val idrRequestsReceived = AtomicLong(0L)

    val lastScoSetupMs = AtomicLong(-1L)
    val lastMicStartupMs = AtomicLong(-1L)
    /** Fixed-point dBFS * 100 (e.g., -4250 = -42.50 dBFS; -9600 = silence floor). */
    val lastMicRmsDbfsX100 = AtomicLong(-9600L)
    /** Fixed-point RTT ms * 100 (-100 = unknown). */
    val lastBrowserRttMsX100 = AtomicLong(-100L)

    /** Frames the send queue refused because it was full, and the frames after them that needed the refused one. */
    val videoDropsQueueFull = AtomicLong(0L)
    val videoDropsUntilKeyframe = AtomicLong(0L)
    /** Time between two frames from the video source. */
    val frameGaps = DurationStats()
    /** Time from a touch's arrival on the phone until it is sent to Android Auto. */
    val touchDelays = DurationStats()

    /** From handing a frame to the network until it left the phone. Android Auto waits that long with flow control. */
    val videoDelivery = DurationStats()
    /** Accepted frames that have not left the phone yet. */
    val videoInFlight = AtomicLong(0L)
    val flowControl = AtomicLong(0L)
    /** Times that the car was there but no delivery report came, so that all frames were released. */
    val flowStalls = AtomicLong(0L)
    /** Restarts of the video that a refused frame made necessary. */
    val videoRestarts = AtomicLong(0L)

    val thermalStatus = AtomicLong(0L)
    /** Share of the way to thermal level 3, which is 1.0. NaN if Android does not say. */
    val thermalHeadroom = AtomicReference(Float.NaN)
    /** The frame rate that the video source may use now, and the one that the heat rule asks for. */
    val maxFps = AtomicLong(60L)
    val heatRuleFps = AtomicLong(60L)
    /** "udp", "tcp" or null while no car is connected. */
    val link = AtomicReference<String?>(null)

    val vpnActive = AtomicLong(0L)
    val wtServerActive = AtomicLong(0L)
    val clientConnected = AtomicLong(0L)
    val scoActive = AtomicLong(0L)
    val wakeLockHeld = AtomicLong(0L)
    val wifiLockHeld = AtomicLong(0L)

    val videoWidth = AtomicLong(1920L)
    val videoHeight = AtomicLong(1080L)
    val videoTargetFps = AtomicLong(60L)

    fun setMicRmsDbfs(rmsDbfs: Double) {
        lastMicRmsDbfsX100.set((rmsDbfs * 100.0).toLong())
    }

    fun getMicRmsDbfs(): Double = lastMicRmsDbfsX100.get() / 100.0

    fun setBrowserRttMs(rttMs: Double) {
        lastBrowserRttMsX100.set((rttMs * 100.0).toLong())
    }

    fun getBrowserRttMs(): Double? {
        val raw = lastBrowserRttMsX100.get()
        return if (raw < 0L) null else raw / 100.0
    }

    fun resetSessionCounters() {
        videoFramesEncoded.set(0L)
        videoFramesSent.set(0L)
        videoFramesDropped.set(0L)
        videoKeyframesSent.set(0L)
        videoBytesSent.set(0L)
        audioFramesSent.set(0L)
        audioBytesSent.set(0L)
        touchEventsReceived.set(0L)
        controlMessagesReceived.set(0L)
        controlMessagesSent.set(0L)
        idrRequestsReceived.set(0L)
        videoDropsQueueFull.set(0L)
        videoDropsUntilKeyframe.set(0L)
        frameGaps.reset()
        touchDelays.reset()
        videoDelivery.reset()
        videoInFlight.set(0L)
        flowStalls.set(0L)
        videoRestarts.set(0L)
        thermalHeadroom.set(Float.NaN)
        maxFps.set(60L)
        heatRuleFps.set(60L)
    }
}
