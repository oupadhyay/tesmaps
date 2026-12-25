package com.tesmaps.app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class CarWaitTest {
    private var clock = 0L
    private val events = mutableListOf<Pair<Long, String>>()

    /** Runs with a fake clock. A car that comes at [carAtMs] cancels the wait, so nothing later happens. */
    private fun wait(hadCar: Boolean, carAtMs: Long = Long.MAX_VALUE) = runBlocking {
        class CarCame : Exception()
        try {
            CarWait.run(
                hadCar,
                onLost = { events += clock to "lost" },
                onReleaseStream = { events += clock to "release" },
                onStop = { events += clock to "stop" },
                sleep = {
                    clock += it
                    if (clock > carAtMs) throw CarCame()
                },
            )
        } catch (_: CarCame) {
        }
    }

    @Test
    fun stopsTenMinutesAfterTheStartWithoutReportingALostCar() {
        wait(hadCar = false)
        assertEquals(listOf(600_000L to "stop"), events)
    }

    @Test
    fun afterACarItReportsTheLossThenFreesTheStreamThenStops() {
        wait(hadCar = true)
        assertEquals(listOf(5_000L to "lost", 60_000L to "release", 600_000L to "stop"), events)
    }

    @Test
    fun aQuickReconnectChangesNothing() {
        wait(hadCar = true, carAtMs = 3_000)
        assertEquals(emptyList<Pair<Long, String>>(), events)
    }

    @Test
    fun aCarBackWithinAMinuteFindsTheStreamStillRunning() {
        wait(hadCar = true, carAtMs = 30_000)
        assertEquals(listOf(5_000L to "lost"), events)
    }
}
