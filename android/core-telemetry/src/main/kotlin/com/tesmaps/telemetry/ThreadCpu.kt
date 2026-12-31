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
        for ((id, ticks) in now) {
            used.merge(names.getValue(id), ticks - (last[id] ?: 0L).coerceAtMost(ticks), Long::plus)
        }
        last = now
        return used.entries
            .filter { it.value > 0 }
            .sortedByDescending { it.value }
            .take(top)
            .associate { it.key to (it.value * msPerTick).toLong() }
    }

    companion object {
        /** The name without its number, and user plus system time in clock ticks. The name can contain spaces and brackets. */
        internal fun parse(stat: String): Pair<String, Long>? {
            val nameStart = stat.indexOf('(')
            val nameEnd = stat.lastIndexOf(')')
            if (nameStart < 0 || nameEnd <= nameStart + 1) return null
            val name = stat.substring(nameStart + 1, nameEnd)
            if (nameEnd + 2 >= stat.length) return null
            val fields = stat.substring(nameEnd + 2).split(' ')
            if (fields.size <= 12) return null
            val utime = fields[11].toLongOrNull() ?: return null
            val stime = fields[12].toLongOrNull() ?: return null
            return group(name) to (utime + stime)
        }

        /** "binder:1234_5" and "Thread-17" are one group each. */
        private fun group(name: String) =
            name.substringBefore(':')
                .trimEnd { it.isDigit() || it == '-' || it == '_' || it == ' ' || it == '#' }
                .ifEmpty { name }
    }
}
