package com.tesmaps.telemetry

import java.util.concurrent.atomic.AtomicLong

/**
 * Lock-free, zero-allocation [AtomicLong] telemetry counters updated on hot media/network threads
 * and sampled at 1 Hz by [TelemetryRecorder].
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

    val lastTouchXNorm = AtomicLong(-1L)
    val lastTouchYNorm = AtomicLong(-1L)
    val lastTouchAction = AtomicLong(-1L)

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
        lastTouchXNorm.set(-1L)
        lastTouchYNorm.set(-1L)
        lastTouchAction.set(-1L)
    }
}
