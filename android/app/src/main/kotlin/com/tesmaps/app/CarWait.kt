package com.tesmaps.app

import kotlinx.coroutines.delay

/** The car's link, as the phone screen shows it. */
enum class CarLink {
    /** No car since the start. */
    NONE,
    CONNECTED,

    /** Just gone. The page often returns at once, for example when it moves from UDP to TCP. */
    RECONNECTING,
    LOST,
}

/** What happens while no car is connected. The caller cancels it when a car connects. */
object CarWait {
    const val LOST_AFTER_MS = 5_000L

    /** Until then a returning page finds Android Auto still running, as it did before. */
    const val RELEASE_STREAM_AFTER_MS = 60_000L
    const val STOP_AFTER_MS = 10 * 60_000L

    suspend fun run(
        hadCar: Boolean,
        onLost: () -> Unit,
        onReleaseStream: () -> Unit,
        onStop: () -> Unit,
        sleep: suspend (Long) -> Unit = { delay(it) },
    ) {
        var waited = 0L
        if (hadCar) {
            sleep(LOST_AFTER_MS)
            onLost()
            sleep(RELEASE_STREAM_AFTER_MS - LOST_AFTER_MS)
            onReleaseStream()
            waited = RELEASE_STREAM_AFTER_MS
        }
        sleep(STOP_AFTER_MS - waited)
        onStop()
    }
}
