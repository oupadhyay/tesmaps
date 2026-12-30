package com.tesmaps.app

import kotlinx.coroutines.delay

/**
 * Starts the stream for a car that just connected.
 *
 * The page sends its resolution and shape within 0.1 s, and that starts the stream. Starting before it with other
 * values cost a restart, which Android Auto answered with a refusal and 5 s more without a picture.
 */
object StreamStart {
    /** A page that is too old to send its choice gets the last one after this. */
    const val PAGE_CONFIG_WAIT_MS = 500L

    /** [lock] guards the video source. [prepare] runs for every car, [start] only if nothing runs yet. */
    suspend fun afterConnect(
        lock: Any,
        isRunning: () -> Boolean,
        isWanted: () -> Boolean,
        prepare: () -> Unit,
        start: () -> Unit,
        sleep: suspend (Long) -> Unit = { delay(it) },
    ) {
        if (!isRunning()) sleep(PAGE_CONFIG_WAIT_MS)
        synchronized(lock) {
            if (!isWanted()) return
            prepare()
            if (!isRunning()) start()
        }
    }
}
