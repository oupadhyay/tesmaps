package com.tesmaps.telemetry

import kotlinx.serialization.Serializable

/** Durations in ms, collected on a hot thread and read once per sample. Keeps the newest [capacity] values. */
class DurationStats(private val capacity: Int = 1024) {
    @Serializable
    data class Summary(val count: Int, val p50: Double, val p95: Double, val max: Double)

    private val values = DoubleArray(capacity)
    private var count = 0
    private var lastMarkNs = 0L

    @Synchronized
    fun add(ms: Double) {
        values[count++ % capacity] = ms
    }

    /** Adds the time since the last mark. */
    @Synchronized
    fun mark(nowNs: Long = System.nanoTime()) {
        if (lastMarkNs != 0L) add((nowNs - lastMarkNs) / 1_000_000.0)
        lastMarkNs = nowNs
    }

    /** Returns null if nothing was added since the last call. */
    @Synchronized
    fun drain(): Summary? {
        if (count == 0) return null
        val sorted = values.copyOf(minOf(count, capacity)).apply { sort() }.asList()
        return Summary(count, round1(percentile(sorted, 50)), round1(percentile(sorted, 95)), round1(sorted.last()))
            .also { count = 0 }
    }

    @Synchronized
    fun reset() {
        count = 0
        lastMarkNs = 0L
    }

    companion object {
        /** Nearest rank, from a sorted list that is not empty. */
        fun percentile(sorted: List<Double>, percent: Int): Double =
            sorted[((sorted.size * percent + 99) / 100 - 1).coerceIn(0, sorted.size - 1)]

        fun round1(value: Double): Double = kotlin.math.round(value * 10.0) / 10.0
    }
}
