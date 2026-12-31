package com.tesmaps.app

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PerformanceHintManager
import androidx.annotation.RequiresApi
import java.io.File
import kotlin.math.abs

/**
 * Pure JVM-testable cadence & thermal gating policy for ADPF [VideoBoost] across all 4 [PerformanceHint] modes:
 *
 * - [PerformanceHint.OFF]: closed, zero syscalls/IPC.
 * - [PerformanceHint.ON]: legacy 0.4.1 cadence (report every valid frame while thermal status < MODERATE, target 3 ms).
 * - [PerformanceHint.DECIMATED]: 20-frame (~3 Hz) heartbeat + spike/shift immediate reports + THERMAL_STATUS_LIGHT cutoff, target 6 ms.
 * - [PerformanceHint.EFFICIENT]: Android 15+ `setPreferPowerEfficiency(true)` + decimated heartbeat + THERMAL_STATUS_LIGHT cutoff, target 6 ms.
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

    /** Returns true if [workNs] should be sent over Binder via `reportActualWorkDuration` under [mode]. */
    fun shouldReport(workNs: Long, mode: PerformanceHint = PerformanceHint.DECIMATED): Boolean {
        if (mode == PerformanceHint.OFF) return false
        if (workNs !in 1..maxWorkNs) return false
        if (mode == PerformanceHint.ON) {
            lastReportedWorkNs = workNs
            framesSinceReport = 0
            return true
        }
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
        const val THERMAL_STATUS_LIGHT = 1
        const val THERMAL_STATUS_MODERATE = 2
        /** Legacy 0.4.1 work target (3 ms). */
        const val LEGACY_TARGET_NS = 3_000_000L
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

        /** Decimated/efficient cutoff: boost only while thermally cool (`THERMAL_STATUS_NONE` == 0). */
        fun isThermalAllowed(thermalStatus: Int): Boolean =
            isThermalAllowed(PerformanceHint.DECIMATED, thermalStatus)

        /** Mode-aware thermal cutoff (`ON` stops at MODERATE; `DECIMATED`/`EFFICIENT` stop at LIGHT; `OFF` never runs). */
        fun isThermalAllowed(mode: PerformanceHint, thermalStatus: Int): Boolean = when (mode) {
            PerformanceHint.OFF -> false
            PerformanceHint.ON -> thermalStatus < THERMAL_STATUS_MODERATE
            PerformanceHint.DECIMATED, PerformanceHint.EFFICIENT -> thermalStatus == THERMAL_STATUS_NONE
        }

        /** Resolves the active [PerformanceHint] mode after applying thermal gating. */
        fun effectiveMode(wanted: PerformanceHint, thermalStatus: Int): PerformanceHint =
            if (isThermalAllowed(wanted, thermalStatus)) wanted else PerformanceHint.OFF

        /** Target work duration in nanoseconds for `createHintSession`. */
        fun targetNs(mode: PerformanceHint): Long = when (mode) {
            PerformanceHint.ON -> LEGACY_TARGET_NS
            PerformanceHint.DECIMATED, PerformanceHint.EFFICIENT -> TARGET_NS
            PerformanceHint.OFF -> 0L
        }

        /** Whether Android 15+ `setPreferPowerEfficiency(true)` should be enabled on the hint session. */
        fun preferPowerEfficiency(mode: PerformanceHint): Boolean = mode == PerformanceHint.EFFICIENT
    }
}

/**
 * Tells Android how long the video threads work on each frame, supporting all 4 [PerformanceHint] modes:
 * `off` (default, zero syscalls/IPC), `on` (0.4.1 cadence), `decimated` (<=3 Hz + light cutoff), and
 * `efficient` (Android 15+ `setPreferPowerEfficiency(true)` + decimated + light cutoff).
 */
class VideoBoost(context: Context, private val onEvent: (String) -> Unit) {
    private val manager =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) context.getSystemService(PerformanceHintManager::class.java) else null

    private val policy = VideoBoostPolicy()

    @Volatile private var restart = true
    @Volatile private var active = false
    @Volatile private var activeMode = PerformanceHint.OFF
    private var session: PerformanceHintManager.Session? = null
    private var frameThread: Thread? = null
    private var lastCpuNs = 0L

    /** The threads that send the video depend on the link, so start over for each new client. */
    fun onNewLink() {
        restart = true
    }

    /** Call on the thread that carries the frame. */
    fun onFrame(wanted: PerformanceHint, thermalStatus: Int) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager == null) return
        val effective = VideoBoostPolicy.effectiveMode(wanted, thermalStatus)
        // Lock-free, syscall-free fast path while OFF and already stopped.
        if (effective == PerformanceHint.OFF && activeMode == PerformanceHint.OFF && !active) return
        onFrameSynchronized(effective)
    }

    @Synchronized
    private fun onFrameSynchronized(effective: PerformanceHint) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager == null) return
        if (effective == PerformanceHint.OFF) {
            stop()
            return
        }
        if (effective != activeMode) {
            activeMode = effective
            restart = true
        }
        // A restarted video source brings a new thread.
        if (frameThread !== Thread.currentThread()) {
            frameThread = Thread.currentThread()
            restart = true
        }
        // If this phone did not support creating a session for this mode, skip CPU syscalls until restart/mode change.
        if (!restart && !active) return

        if (restart) {
            restart = false
            policy.reset()
            start(manager, effective)
            // Anchor CPU clock AFTER start() so /proc/self/task scan and Binder creation never inflate the first workNs.
            lastCpuNs = if (active) Debug.threadCpuTimeNanos() else 0L
            return
        }
        val cpuNs = Debug.threadCpuTimeNanos()
        val prevCpuNs = lastCpuNs
        lastCpuNs = cpuNs
        if (prevCpuNs <= 0L) return
        val workNs = cpuNs - prevCpuNs
        if (policy.shouldReport(workNs, effective)) {
            runCatching { session?.reportActualWorkDuration(workNs) }
        }
    }

    @Synchronized
    fun stop() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching { session?.close() }
        session = null
        active = false
        activeMode = PerformanceHint.OFF
        restart = true
        lastCpuNs = 0L
        policy.reset()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun start(manager: PerformanceHintManager, mode: PerformanceHint) {
        runCatching { session?.close() }
        val threads = videoThreads(File("/proc/self/task"))
        val created = runCatching {
            manager.createHintSession(threads, VideoBoostPolicy.targetNs(mode))
        }.getOrNull()
        session = created
        active = created != null
        activeMode = mode
        if (created != null && VideoBoostPolicy.preferPowerEfficiency(mode) &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM
        ) {
            runCatching { created.setPreferPowerEfficiency(true) }
        }
        onEvent(if (created != null) "${mode.id} for ${threads.size} threads" else "not supported by this phone")
    }

    companion object {
        /** Linux cuts thread names to 15 characters: "tesmaps-ws-write" is the WebSocket writer. */
        private val NAMES = setOf("tesmaps-aap", "tesmaps-wt", "tesmaps-ws-writ")

        fun isAllowed(thermalStatus: Int): Boolean = VideoBoostPolicy.isThermalAllowed(thermalStatus)

        fun isAllowed(mode: PerformanceHint, thermalStatus: Int): Boolean =
            VideoBoostPolicy.isThermalAllowed(mode, thermalStatus)

        internal fun videoThreads(tasks: File): IntArray = tasks.listFiles().orEmpty()
            .filter { task -> runCatching { File(task, "comm").readText().trim() }.getOrNull() in NAMES }
            .mapNotNull { it.name.toIntOrNull() }
            .toIntArray()
    }
}
