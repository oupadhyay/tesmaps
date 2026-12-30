package com.tesmaps.app

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PerformanceHintManager
import androidx.annotation.RequiresApi
import java.io.File
import kotlin.math.abs

/**
 * Pure JVM-testable cadence & thermal gating policy for ADPF [VideoBoost].
 *
 * - Stops boosting at `THERMAL_STATUS_LIGHT` (1) so PowerHAL stops heating the phone as soon as it warms.
 * - Uses a balanced 6 ms work target (`TARGET_NS`) instead of 3 ms to avoid pegging big cores.
 * - Decimates `reportActualWorkDuration` Binder IPCs from 60 Hz down to 3 Hz (every 20 frames) under steady load,
 *   while still reporting immediately on >4 ms work spikes or significant (>=25% and >=0.5 ms) load shifts.
 */
internal class VideoBoostPolicy(
    private val warnWorkNs: Long = WARN_WORK_NS,
    private val heartbeatFrames: Int = HEARTBEAT_FRAMES,
    private val minSignificantDeltaNs: Long = MIN_SIGNIFICANT_DELTA_NS,
    private val maxWorkNs: Long = MAX_WORK_NS,
) {
    private var lastReportedWorkNs: Long = 0L
    private var framesSinceReport: Int = 0

    fun reset() {
        lastReportedWorkNs = 0L
        framesSinceReport = 0
    }

    /** Returns true if [workNs] should be sent over Binder via `reportActualWorkDuration`. */
    fun shouldReport(workNs: Long): Boolean {
        if (workNs !in 1..maxWorkNs) return false
        framesSinceReport++
        val prev = lastReportedWorkNs
        val delta = abs(workNs - prev)
        val significantChange = prev > 0L && delta >= minSignificantDeltaNs && delta * 4L >= prev
        val report = prev == 0L ||
            workNs > warnWorkNs ||
            significantChange ||
            framesSinceReport >= heartbeatFrames
        if (report) {
            lastReportedWorkNs = workNs
            framesSinceReport = 0
        }
        return report
    }

    companion object {
        const val THERMAL_STATUS_NONE = 0
        /** Balanced target out of the 16.7 ms 60 fps budget so PowerHAL does not peg big cores needlessly. */
        const val TARGET_NS = 6_000_000L
        /** Report immediately when per-frame CPU work exceeds 4 ms so PowerHAL ramps before jitter hits. */
        const val WARN_WORK_NS = 4_000_000L
        /** Require >=0.5 ms absolute change alongside >=25% relative change so sub-ms noise does not flood Binder. */
        const val MIN_SIGNIFICANT_DELTA_NS = 500_000L
        /** Low-rate heartbeat: 1 Binder IPC every 20 frames (3 Hz at 60 fps -> 20x fewer IPCs). */
        const val HEARTBEAT_FRAMES = 20
        /** More means that the thread also did something else, such as starting Android Auto. */
        const val MAX_WORK_NS = 100_000_000L

        /** Boost only while thermally cool (`THERMAL_STATUS_NONE` == 0); stop at `THERMAL_STATUS_LIGHT` (1)+. */
        fun isThermalAllowed(thermalStatus: Int): Boolean = thermalStatus == THERMAL_STATUS_NONE
    }
}

/**
 * Tells Android how long the video threads work on each frame, so that it raises the CPU speed before frames queue up
 * and not after, while decimating Binder IPCs (>15x fewer calls) and disabling boost as soon as the phone warms.
 */
class VideoBoost(context: Context, private val onEvent: (String) -> Unit) {
    private val manager =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) context.getSystemService(PerformanceHintManager::class.java) else null

    private val policy = VideoBoostPolicy()

    @Volatile private var restart = true
    @Volatile private var active = false
    private var session: PerformanceHintManager.Session? = null
    private var frameThread: Thread? = null
    private var lastCpuNs = 0L

    /** The threads that send the video depend on the link, so start over for each new client. */
    fun onNewLink() {
        restart = true
    }

    /** Call on the thread that carries the frame. [allowed] is false while the phone is warm or hot. */
    fun onFrame(allowed: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager == null) return
        // Lock-free, syscall-free fast path while thermally disabled and already stopped.
        if (!allowed && !active) return
        onFrameSynchronized(allowed)
    }

    @Synchronized
    private fun onFrameSynchronized(allowed: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager == null) return
        if (!allowed) {
            stop()
            return
        }
        val cpuNs = Debug.threadCpuTimeNanos()
        val prevCpuNs = lastCpuNs
        lastCpuNs = cpuNs
        // A restarted video source brings a new thread.
        if (frameThread !== Thread.currentThread()) {
            frameThread = Thread.currentThread()
            restart = true
        }
        if (restart) {
            restart = false
            policy.reset()
            start(manager)
            return
        }
        if (prevCpuNs <= 0L) return
        val workNs = cpuNs - prevCpuNs
        if (policy.shouldReport(workNs)) {
            runCatching { session?.reportActualWorkDuration(workNs) }
        }
    }

    @Synchronized
    fun stop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching { session?.close() }
        session = null
        active = false
        restart = true
        lastCpuNs = 0L
        policy.reset()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun start(manager: PerformanceHintManager) {
        runCatching { session?.close() }
        val threads = videoThreads(File("/proc/self/task"))
        session = runCatching { manager.createHintSession(threads, VideoBoostPolicy.TARGET_NS) }.getOrNull()
        active = session != null
        onEvent(if (session != null) "on for ${threads.size} threads" else "not supported by this phone")
    }

    companion object {
        /** Linux cuts thread names to 15 characters: "tesmaps-ws-write" is the WebSocket writer. */
        private val NAMES = setOf("tesmaps-aap", "tesmaps-wt", "tesmaps-ws-writ")

        fun isAllowed(thermalStatus: Int): Boolean = VideoBoostPolicy.isThermalAllowed(thermalStatus)

        internal fun videoThreads(tasks: File): IntArray = tasks.listFiles().orEmpty()
            .filter { task -> runCatching { File(task, "comm").readText().trim() }.getOrNull() in NAMES }
            .mapNotNull { it.name.toIntOrNull() }
            .toIntArray()
    }
}
