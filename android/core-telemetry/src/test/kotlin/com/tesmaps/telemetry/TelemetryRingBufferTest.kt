package com.tesmaps.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TelemetryRingBufferTest {

    @Test
    fun wrapsChronologicallyAtCapacity() {
        val ring = TelemetryRingBuffer<Int>(capacity = 4)
        assertNull(ring.latest())
        assertEquals(0, ring.size)

        for (i in 1..6) {
            ring.add(i)
        }
        assertEquals(4, ring.size)
        assertEquals(6, ring.latest())
        assertEquals(listOf(3, 4, 5, 6), ring.snapshot())

        ring.clear()
        assertEquals(0, ring.size)
        assertNull(ring.latest())
        assertEquals(emptyList<Int>(), ring.snapshot())
    }

    @Test
    fun defaultCapacityCovers30MinutesAt1Hz() {
        assertEquals(1800, TelemetryRingBuffer.DEFAULT_CAPACITY)
    }
}
