package com.tesmaps.app

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PerformanceHintManager
import androidx.annotation.RequiresApi
import java.io.File

/**
 * Tells Android how long the video threads work on each frame, so that it raises the CPU speed before frames queue up
 * and not after. Unproven: only a phone can show whether it helps or only heats, so [Tuning.performanceHint] can turn it
 * off or make it prefer the small cores.
 */
class VideoBoost(context: Context, private val onEvent: (String) -> Unit) {
    private val manager =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) context.getSystemService(PerformanceHintManager::class.java) else null

    @Volatile private var restart = true
    private var session: PerformanceHintManager.Session? = null
    private var frameThread: Thread? = null
    private var lastCpuNs = 0L
    private var mode = PerformanceHint.OFF

    /** The threads that send the video depend on the link, so start over for each new client. */
    fun onNewLink() {
        restart = true
    }

    /** Call on the thread that carries the frame, with [PerformanceHint.OFF] while the phone is too hot for more CPU speed. */
    @Synchronized
    fun onFrame(wanted: PerformanceHint) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || manager == null) return
        if (wanted != mode) {
            mode = wanted
            restart = true
        }
        if (wanted == PerformanceHint.OFF) return stop()
        val cpuNs = Debug.threadCpuTimeNanos()
        val workNs = cpuNs - lastCpuNs
        lastCpuNs = cpuNs
        // A restarted video source brings a new thread.
        if (frameThread !== Thread.currentThread()) {
            frameThread = Thread.currentThread()
            restart = true
        }
        if (restart) {
            restart = false
            start(manager)
        } else if (workNs in 1..MAX_WORK_NS) {
            runCatching { session?.reportActualWorkDuration(workNs) }
        }
    }

    @Synchronized
    fun stop() {
        if (session == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatching { session?.close() }
        session = null
        restart = true
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun start(manager: PerformanceHintManager) {
        runCatching { session?.close() }
        val threads = videoThreads(File("/proc/self/task"))
        session = runCatching { manager.createHintSession(threads, TARGET_NS) }.getOrNull()
        if (mode == PerformanceHint.EFFICIENT && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            runCatching { session?.setPreferPowerEfficiency(true) }
        }
        onEvent(if (session != null) "${mode.id} for ${threads.size} threads" else "not supported by this phone")
    }

    companion object {
        /** A small part of the 16.7 ms between frames: the network threads and the car still need the rest. */
        private const val TARGET_NS = 3_000_000L
        /** More means that the thread also did something else, such as starting Android Auto. */
        private const val MAX_WORK_NS = 100_000_000L

        /** Linux cuts thread names to 15 characters: "tesmaps-ws-write" is the WebSocket writer. */
        private val NAMES = setOf("tesmaps-aap", "tesmaps-wt", "tesmaps-ws-writ")

        internal fun videoThreads(tasks: File): IntArray = tasks.listFiles().orEmpty()
            .filter { task -> runCatching { File(task, "comm").readText().trim() }.getOrNull() in NAMES }
            .mapNotNull { it.name.toIntOrNull() }
            .toIntArray()
    }
}
