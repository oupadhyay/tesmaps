package com.tesmaps.telemetry

/**
 * Thread-safe fixed-capacity ring buffer storing the last [capacity] telemetry samples
 * (default 1,800 samples = 30 minutes at 1 Hz).
 */
class TelemetryRingBuffer<T>(
    val capacity: Int = DEFAULT_CAPACITY,
) {
    init {
        require(capacity > 0) { "Ring buffer capacity must be positive, got $capacity" }
    }

    private val lock = Any()
    private val items = arrayOfNulls<Any>(capacity)
    private var head = 0
    private var count = 0

    fun add(item: T) = synchronized(lock) {
        items[head] = item
        head = (head + 1) % capacity
        if (count < capacity) count++
    }

    val size: Int
        get() = synchronized(lock) { count }

    @Suppress("UNCHECKED_CAST")
    fun latest(): T? = synchronized(lock) {
        if (count == 0) return null
        val idx = (head - 1 + capacity) % capacity
        items[idx] as T
    }

    /**
     * Returns all buffered items in oldest-to-newest chronological order.
     */
    @Suppress("UNCHECKED_CAST")
    fun snapshot(): List<T> = synchronized(lock) {
        if (count == 0) return emptyList()
        val out = ArrayList<T>(count)
        val start = if (count < capacity) 0 else head
        for (i in 0 until count) {
            out.add(items[(start + i) % capacity] as T)
        }
        out
    }

    fun clear() = synchronized(lock) {
        items.fill(null)
        head = 0
        count = 0
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 1_800 // 30 min @ 1 Hz
    }
}
