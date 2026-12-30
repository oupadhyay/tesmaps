package com.tesmaps.telemetry

import kotlinx.serialization.Serializable

/** Durations in ms, collected on a hot thread and read once per sample. Keeps the newest [capacity] values. */
class DurationStats(private val capacity: Int = 1024) {
    @Serializable
    data class Summary(val count: Int, val p50: Double, val p95: Double, val max: Double)

    private val values = DoubleArray(capacity)
    private var writeIndex = 0
    private var count = 0
    private var lastMarkNs = 0L

    @Synchronized
    fun add(ms: Double) {
        values[writeIndex] = ms
        if (++writeIndex == capacity) writeIndex = 0
        count++
    }

    /** Adds the time since the last mark. */
    @Synchronized
    fun mark(nowNs: Long = System.nanoTime()) {
        val prev = lastMarkNs
        lastMarkNs = nowNs
        if (prev != 0L) {
            values[writeIndex] = (nowNs - prev) * 1e-6
            if (++writeIndex == capacity) writeIndex = 0
            count++
        }
    }

    /** Returns null if nothing was added since the last call. */
    @Synchronized
    fun drain(): Summary? {
        val total = count
        if (total == 0) return null
        val n = minOf(total, capacity)
        sortInPlace(values, n)
        count = 0
        writeIndex = 0
        return Summary(
            total,
            round1(percentile(values, n, 50)),
            round1(percentile(values, n, 95)),
            round1(values[n - 1]),
        )
    }

    @Synchronized
    fun reset() {
        count = 0
        writeIndex = 0
        lastMarkNs = 0L
    }

    companion object {
        /** Nearest rank, from a sorted list that is not empty. */
        fun percentile(sorted: List<Double>, percent: Int): Double =
            sorted[((sorted.size * percent + 99) / 100 - 1).coerceIn(0, sorted.size - 1)]

        /** Zero-boxing nearest rank on a sorted primitive [DoubleArray] prefix of length [size] > 0. */
        fun percentile(sorted: DoubleArray, size: Int, percent: Int): Double =
            sorted[((size * percent + 99) / 100 - 1).coerceIn(0, size - 1)]

        fun round1(value: Double): Double = kotlin.math.round(value * 10.0) / 10.0

        /**
         * Zero-allocation in-place introsort (fast O(n) sorted check + insertion sort + median-of-3 quicksort
         * with heapsort fallback) so [drain] allocates zero temporary arrays.
         */
        internal fun sortInPlace(a: DoubleArray, n: Int) {
            if (n <= 1) return
            var alreadySorted = true
            for (i in 1 until n) {
                if (a[i] < a[i - 1]) {
                    alreadySorted = false
                    break
                }
            }
            if (alreadySorted) return
            val maxDepth = (31 - Integer.numberOfLeadingZeros(n)) * 2
            introSort(a, 0, n - 1, maxDepth)
        }

        private fun introSort(a: DoubleArray, low: Int, high: Int, depthLimit: Int) {
            var lo = low
            var hi = high
            var depth = depthLimit
            while (hi - lo > 24) {
                if (depth == 0) {
                    heapSort(a, lo, hi)
                    return
                }
                depth--
                val mid = (lo + hi) ushr 1
                if (a[mid] < a[lo]) swap(a, lo, mid)
                if (a[hi] < a[lo]) swap(a, lo, hi)
                if (a[hi] < a[mid]) swap(a, mid, hi)
                val pivot = a[mid]
                var i = lo
                var j = hi
                while (true) {
                    while (a[i] < pivot) i++
                    while (a[j] > pivot) j--
                    if (i >= j) break
                    swap(a, i, j)
                    i++
                    j--
                }
                if (j - lo < hi - j) {
                    introSort(a, lo, j, depth)
                    lo = j + 1
                } else {
                    introSort(a, j + 1, hi, depth)
                    hi = j
                }
            }
            insertionSort(a, lo, hi)
        }

        private fun insertionSort(a: DoubleArray, lo: Int, hi: Int) {
            for (i in lo + 1..hi) {
                val key = a[i]
                var j = i - 1
                while (j >= lo && a[j] > key) {
                    a[j + 1] = a[j]
                    j--
                }
                a[j + 1] = key
            }
        }

        private fun heapSort(a: DoubleArray, lo: Int, hi: Int) {
            val len = hi - lo + 1
            for (i in len / 2 - 1 downTo 0) siftDown(a, lo, i, len)
            for (end in len - 1 downTo 1) {
                swap(a, lo, lo + end)
                siftDown(a, lo, 0, end)
            }
        }

        private fun siftDown(a: DoubleArray, offset: Int, start: Int, len: Int) {
            var root = start
            while (true) {
                val left = root * 2 + 1
                if (left >= len) break
                var largest = root
                if (a[offset + left] > a[offset + largest]) largest = left
                val right = left + 1
                if (right < len && a[offset + right] > a[offset + largest]) largest = right
                if (largest == root) break
                swap(a, offset + root, offset + largest)
                root = largest
            }
        }

        private fun swap(a: DoubleArray, i: Int, j: Int) {
            val tmp = a[i]
            a[i] = a[j]
            a[j] = tmp
        }
    }
}
