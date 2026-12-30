package com.tesmaps.telemetry

import java.io.File

/**
 * CPU time of this app by thread name, from Linux's `/proc/self/task`. Reads one small file for each thread, so ask
 * for it about once a minute.
 */
class ThreadCpu(private val tasks: File = File("/proc/self/task"), private val msPerTick: Double = 10.0) {
    private var last: Map<String, Long> = emptyMap()

    /** Milliseconds since the last call for each name, the busiest [top] of them. Threads that ended are missing. */
    fun sinceLastCall(top: Int = 10): Map<String, Long> {
        val now = HashMap<String, Long>()
        val names = HashMap<String, String>()
        for (task in tasks.listFiles().orEmpty()) {
            val (name, ticks) = runCatching { parse(File(task, "stat").readText()) }.getOrNull() ?: continue
            now[task.name] = ticks
            names[task.name] = name
        }
        val used = HashMap<String, Long>()
        for ((id, ticks) in now) used.merge(names.getValue(id), ticks - (last[id] ?: 0L).coerceAtMost(ticks), Long::plus)
        last = now
        return used.entries.filter { it.value > 0 }.sortedByDescending { it.value }.take(top)
            .associate { it.key to (it.value * msPerTick).toLong() }
    }

    companion object {
        /** The name without its number, and user plus system time in clock ticks. The name can contain spaces and brackets. */
        internal fun parse(stat: String): Pair<String, Long>? {
            val nameEnd = stat.lastIndexOf(')')
            val name = stat.substring(stat.indexOf('(') + 1, nameEnd.coerceAtLeast(0)).ifEmpty { return null }
            val fields = stat.substring(nameEnd + 2).split(' ')
            val ticks = fields[11].toLong() + fields[12].toLong()
            return group(name) to ticks
        }

        /** "binder:1234_5" and "Thread-17" are one group each. */
        private fun group(name: String) =
            name.substringBefore(':').trimEnd { it.isDigit() || it == '-' || it == '_' || it == ' ' || it == '#' }.ifEmpty { name }
    }
}
